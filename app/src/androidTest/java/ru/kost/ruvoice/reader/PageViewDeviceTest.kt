package ru.kost.ruvoice.reader

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.text.TextPaint
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import ru.kost.ruvoice.accessibilityChecks
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.restorePrefs
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PageViewDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = ins.targetContext
    private val sp: SharedPreferences = ctx.getSharedPreferences("reading", Context.MODE_PRIVATE)
    private lateinit var saved: Map<String, *>
    private lateinit var prefs: ReadingPrefs

    @Before fun save() { saved = HashMap(sp.all); sp.edit().clear().commit(); prefs = ReadingPrefs(ctx) }
    @After fun restore() { restorePrefs(sp, saved) }

    private fun book(vararg ps: Pair<ParaKind, String>, lang: String = "ru", notes: Map<Int, List<NoteRef>> = emptyMap()): BookDoc {
        var off = 0
        val paras = ps.mapIndexed { i, (k, t) -> Para(k, t, emptyList(), notes[i] ?: emptyList(), off).also { off += t.length + 1 } }
        return BookDoc("t", "a", lang, listOf(Chapter("c", paras)), emptyMap(), null)
    }

    private fun <T> main(f: () -> T): T { var r: T? = null; ins.runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }

    private fun awaitPage(bp: BookPages, off: Int): Page {
        val end = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < end) { main { bp.pageAt(off) }?.let { return it }; Thread.sleep(20) }
        fail("страница $off не сверстана"); throw IllegalStateException()
    }

    /** PageView во весь экран, стоймя: телефон с тестами может лежать на боку. */
    private fun place(sc: ActivityScenario<TestHostActivity>): PageView {
        sc.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        var upright = false
        val end = System.currentTimeMillis() + 5000
        while (!upright && System.currentTimeMillis() < end) { sc.onActivity { upright = it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }; Thread.sleep(20) }
        lateinit var pv: PageView
        sc.onActivity { pv = PageView(it); it.setContentView(pv) }
        return pv
    }

    /** Активити с PageView во весь экран; [size] - ширина и высота страницы для BookPages, по умолчанию область текста View. */
    /** [before] - после верстки первой страницы, до показа. */
    private fun withView(doc: BookDoc, size: ((PageView) -> Pair<Int, Int>)? = null, images: BookImageSource? = null,
                         before: () -> Unit = {}, test: (PageView, BookPages) -> Unit) {
        ActivityScenario.launch(TestHostActivity::class.java).use { sc ->
            val pv = place(sc)
            val end = System.currentTimeMillis() + 5000
            while (main { pv.width } == 0 && System.currentTimeMillis() < end) Thread.sleep(20)
            val bp = main { val (w, h) = size?.invoke(pv) ?: (pv.textWidth to pv.textHeight); BookPages(doc, w, h, prefs, TextPaint(), {}, images) }
            try {
                val p = awaitPage(bp, 0)
                before()
                main { pv.book = bp; pv.page = p }
                ins.waitForIdleSync()
                test(pv, bp)
            } finally { bp.close() }
        }
    }

    private fun tap(pv: PageView, x: Float, y: Float) = ins.runOnMainSync {
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0)
        pv.dispatchTouchEvent(down); pv.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
    }

    /** Только на главном потоке (внутри main). */
    private fun provider(pv: PageView): AccessibilityNodeProvider = pv.accessibilityNodeProvider!!
    /** id узла по порядку на странице (в самой странице id от места в книге). */
    private fun id(pv: PageView, i: Int) = if (i == AccessibilityNodeProvider.HOST_VIEW_ID) i else pv.nodeIds[i]
    private fun node(pv: PageView, i: Int): AccessibilityNodeInfo = main { provider(pv).createAccessibilityNodeInfo(id(pv, i)) }!!
    /** Границы узла в координатах PageView. */
    private fun bounds(pv: PageView, id: Int): Rect {
        val r = Rect(); node(pv, id).getBoundsInScreen(r)
        val loc = IntArray(2); main { pv.getLocationOnScreen(loc) }
        r.offset(-loc[0], -loc[1]); return r
    }

    private val long = "Подпоручик Ржевский неторопливо рассматривал достопримечательности провинциального города, " +
        "размышлял о превратностях судьбы и думал о том, что завтра снова придется вставать рано"

    @Test fun noteTapCallsOnNote() {
        val text = "$long, а потом вспомнил сноску[1] и пошел дальше."
        val at = text.indexOf("[1]") + 3
        withView(book(ParaKind.TEXT to text, notes = mapOf(0 to listOf(NoteRef(at, "n1", "[1]"))))) { pv, _ ->
            val notes = ArrayList<String>(); val zones = ArrayList<Zone>()
            main { pv.onNote = { notes += it }; pv.onZone = { zones += it } }
            assertEquals(2, node(pv, AccessibilityNodeProvider.HOST_VIEW_ID).childCount)
            assertEquals(ctx.getString(R.string.reader_note, "1"), node(pv, 1).contentDescription?.toString())
            val r = bounds(pv, 1)
            tap(pv, r.exactCenterX(), r.exactCenterY())
            assertEquals(listOf("n1"), notes)
            assertTrue(zones.isEmpty())
            val cl = main { pv.chapterLayout }!!
            tap(pv, pv.textLeft + 5f, pv.textTop + cl.layouts[0].getLineBottom(0) / 2f)
            assertEquals(listOf(Zone.PREV), zones)
            assertEquals(1, notes.size)
        }
    }

    /** Метка закладки на правом поле у своей строки; рядом листание, а у чтеца - состояние и действие на абзаце. */
    @Test fun markRibbonTapAndAction() {
        val second = long.length + 1
        withView(book(ParaKind.TEXT to long, ParaKind.TEXT to "$long.")) { pv, _ ->
            val got = ArrayList<List<Int>>(); val zones = ArrayList<Zone>()
            main { pv.onMark = { got += it }; pv.onZone = { zones += it }; pv.marked(listOf(second)) }
            val r = main { pv.ribbons.single() }.second
            assertTrue("$r на поле", r.left >= pv.textLeft + pv.textWidth && r.right <= pv.width)
            assertTrue("чернила", draw(pv).let { b -> b.getPixel(r.centerX().toInt(), r.top.toInt() + 3) != b.getPixel(1, 1) })
            tap(pv, r.centerX(), r.centerY()); assertEquals(listOf(listOf(second)), got); assertTrue(zones.isEmpty())
            tap(pv, pv.width - 5f, r.centerY() + 60 * ctx.resources.displayMetrics.density); assertEquals(listOf(Zone.NEXT), zones)

            assertNull(androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node(pv, 0)).stateDescription)
            val info = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node(pv, 1))
            assertEquals(ctx.getString(R.string.reader_mark_here), info.stateDescription?.toString())
            assertEquals(ctx.getString(R.string.reader_mark_note), info.actionList.single { it.id == R.id.reader_mark_note }.label?.toString())
            assertTrue(main { provider(pv).performAction(id(pv, 1), R.id.reader_mark_note, null) }); assertEquals(2, got.size)
            main { pv.marked(emptyList()) }; assertTrue(main { pv.ribbons }.isEmpty())
        }
    }

    @Test fun offsetAtFindsWord() {
        val doc = book(ParaKind.TEXT to long, ParaKind.TEXT to "Второй абзац.")
        withView(doc) { pv, _ ->
            val l = main { pv.chapterLayout }!!.layouts[0]
            val off = main { pv.offsetAt(pv.textLeft + pv.textWidth / 2f, pv.textTop + l.getLineBottom(0) / 2f) }!!
            assertTrue("$off вне первой строки", off in l.getLineStart(0) until l.getLineEnd(0))
        }
    }

    /** Выключка по ширине раздвигает слова, а Layout отвечает местами без нее: подсветка и касание обязаны попадать в слово
     *  там, где оно нарисовано. */
    @Test fun justifiedWordsMatchInk() = wordsMatchInk()
    /** И когда буквы раздвинуты. Шрифт мельче: в короткой строке выключки нет. */
    @Test fun spacedWordsMatchInk() { prefs.letterSpacingEm = 0.12f; prefs.fontSizeSp = 14f; wordsMatchInk() }
    private fun wordsMatchInk() {
        prefs.hyphenation = Hyphenation.NONE
        val text = "$long. ".repeat(4).trim()
        withView(book(ParaKind.TEXT to text)) { pv, _ ->
            val l = main { pv.chapterLayout }!!.layouts[0]
            val bmp = draw(pv); val bg = bmp.getPixel(1, 1)
            for (line in 0 until l.lineCount - 1) {
                val y = pv.textTop + l.getLineTop(line) until pv.textTop + l.getLineBottom(line)
                fun ink(x: Int) = y.any { bmp.getPixel(x, it) != bg }
                val from = l.getLineStart(line)
                val boxes = Regex("\\S+").findAll(text.substring(from, l.getLineEnd(line)).trimEnd()).map { m ->
                    main { pv.highlight(null, from + m.range.first..from + m.range.last) }
                    val r = android.graphics.RectF().also { pv.wordPath.computeBounds(it, true) }
                    val hit = main { pv.offsetAt(r.centerX(), r.centerY()) }!!
                    assertTrue("касание слова ${m.value}: $hit", hit in from + m.range.first..from + m.range.last + 1)
                    r
                }.toList()
                // строка из одного длинного слова не растягивается
                if (boxes.size > 1 && !(prefs.letterSpacingEm > 0 && ChapterLayout.losesSpacing)) assertEquals("конец строки $line", (pv.textLeft + pv.textWidth).toFloat(), boxes.last().right, 2f)
                for (x in pv.textLeft until pv.textLeft + pv.textWidth) if (ink(x))
                    assertTrue("строка $line: буква в $x мимо подсветки $boxes; ${(from until l.getLineEnd(line)).joinToString { "${l.text[it]}${l.getPrimaryHorizontal(it)}" }} ширина ${l.width} ${l.getLineRight(line)}", boxes.any { x >= it.left - 3 && x <= it.right + 3 })
            }
        }
    }

    /** Подсветка строки с переносом сплошная: система оставляла просвет на нарисованном дефисе. */
    @Test fun hyphenIsHighlighted() {
        assumeTrue(Hyphens.rules("ru") != null)
        prefs.hyphenation = Hyphenation.FULL; prefs.justify = false; prefs.marginDp = 60
        val text = "Достопримечательности приморского городка запоминаются путешественникам. ".repeat(5).trim()
        withView(book(ParaKind.TEXT to text)) { pv, _ ->
            val l = main { pv.chapterLayout }!!.layouts[0]
            val line = (0 until l.lineCount - 1).first { l.getLineEnd(it).let { e -> text[e - 1].isLetter() && text[e].isLetter() } }
            main { pv.highlight(0..text.length, null) }
            val r = android.graphics.Region().apply { setPath(pv.sentencePath, android.graphics.Region(0, 0, pv.width, pv.height)) }
            val y = pv.textTop + (l.getLineTop(line) + l.getLineBottom(line)) / 2
            for (x in pv.textLeft + 1 until pv.textLeft + pv.textWidth - 1) assertTrue("просвет в $x", r.contains(x, y))
        }
    }

    /** Системную лупу зовет новая фраза, а не каждое слово, к своей первой строке; после касания две секунды молчим. */
    @Test fun magnifierCalledToNewPhrase() {
        withView(book(ParaKind.TEXT to "$long. ".repeat(4).trim())) { pv, _ ->
            val asked = ArrayList<Rect>()
            main {
                (pv.parent as ViewGroup).removeView(pv)
                (pv.context as Activity).setContentView(object : FrameLayout(pv.context) {
                    override fun requestChildRectangleOnScreen(child: View, r: Rect, now: Boolean): Boolean { asked += Rect(r); return true }
                }.apply { addView(pv) })
            }
            ins.waitForIdleSync(); asked.clear()
            val second = long.length + 2; val l = main { pv.chapterLayout }!!.layouts[0]; val line = l.getLineForOffset(second)
            main { pv.highlight(second..second + long.length, second..second + 10); pv.highlight(second..second + long.length, second + 12..second + 20) }
            val r = asked.single(); val y = pv.textTop + l.getLineTop(line)..pv.textTop + l.getLineBottom(line)
            assertTrue("$r не строка $y", r.top in y && r.bottom in y && r.width() > 0)
            tap(pv, pv.width / 2f, pv.height / 2f)
            main { pv.highlight(0..long.length, null) }
            assertEquals(1, asked.size)
        }
    }

    @Test fun hyphenatedWordAcrossPages() {
        assumeTrue(Hyphens.rules("ru") != null)
        prefs.hyphenation = Hyphenation.NORMAL; prefs.justify = false
        val text = List(80) { "достопримечательностями" }.joinToString(" ")
        val doc = book(ParaKind.TEXT to text)
        var line = -1
        withView(doc, size = { _ ->
            // узкая колонка, как в ChapterLayoutDeviceTest.hyphenationWorks: на широкой NORMAL почти не переносит
            val l = ChapterLayout(0, doc, 200, TextPaint(), prefs).layouts[0]
            line = (1 until l.lineCount - 2).first { val e = l.getLineEnd(it); text[e - 1] != ' ' && text[e] != ' ' }
            200 to l.getLineBottom(line)
        }) { pv, bp ->
            val p1 = main { pv.page }!!
            val cl = main { pv.chapterLayout }!!
            val cut = cl.layouts[0].getLineEnd(line)
            assertEquals("страница кончается внутри слова", cut, p1.endOffset)
            val word = (text.lastIndexOf(' ', cut) + 1)..(text.indexOf(' ', cut) - 1)
            main { pv.highlight(null, word) }
            assertFalse("на первой странице нет начала слова", main { pv.wordPath.isEmpty })
            val p2 = main { bp.next(p1) }!!
            main { pv.page = p2 }
            assertFalse("на второй странице нет конца слова", main { pv.wordPath.isEmpty })
            main { pv.highlight(null, 0 until cl.layouts[0].getLineStart(line)) }  // весь текст до строки с переносом
            val diag = main { val r = android.graphics.RectF(); pv.wordPath.computeBounds(r, true); "p1=$p1 p2=$p2 page=${pv.page} bounds=$r" }
            assertTrue("слово с первой страницы подсвечено на второй: $diag", main { pv.wordPath.isEmpty })
        }
    }

    @Test fun accessibilityNodesPerParagraph() {
        val texts = listOf("Первый абзац.", "Второй абзац подлиннее.", "Третий.")
        withView(book(*texts.map { ParaKind.TEXT to it }.toTypedArray())) { pv, _ ->
            assertEquals(3, node(pv, AccessibilityNodeProvider.HOST_VIEW_ID).childCount)
            assertEquals(texts, (0..2).map { node(pv, it).text.toString() })
            assertEquals(ctx.getString(R.string.reader_page_of, 1, 1), main { pv.contentDescription }.toString())
        }
    }

    /** Подпись уточнилась (та же страница присвоена заново, в том числе равной копией): фокус TalkBack остается на
     *  абзаце. Перенос на первый абзац только при смене страницы. */
    @Test fun samePageReassignKeepsFocus() {
        withView(book(ParaKind.TEXT to List(30) { long }.joinToString(" "))) { pv, bp ->
            val p = main { pv.page }!!
            val n0 = main { pv.focusMoves }
            main { pv.page = p; pv.page = p.copy() }
            assertEquals(n0, main { pv.focusMoves })
            val p2 = main { bp.next(p) }!!
            main { pv.page = p2 }
            assertEquals(n0 + 1, main { pv.focusMoves })
        }
    }

    /** Листание у чтеца есть только там, где есть куда листать; на краю книги действие не выполняется. */
    @Test fun scrollActionsTurnPages() {
        withView(book(ParaKind.TEXT to List(40) { long }.joinToString(" "))) { pv, bp ->
            val host = AccessibilityNodeProvider.HOST_VIEW_ID
            fun offered() = node(pv, host).actionList.map { it.id }.filter { it == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || it == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }.toSet()
            fun scroll(a: Int) = main { provider(pv).performAction(host, a, null) }
            val zones = ArrayList<Zone>()
            main { pv.onZone = { zones += it } }
            assertTrue(node(pv, host).isScrollable)
            assertEquals(setOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), offered())
            assertFalse("с первой страницы назад некуда", scroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            assertTrue(scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            main { pv.page = bp.next(pv.page!!) }
            assertEquals(setOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD), offered())
            assertTrue(scroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            main { pv.page = bp.pageAt(bp.length - 1) }
            assertEquals(setOf(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD), offered())
            assertFalse("с последней страницы вперед некуда", scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            assertEquals(listOf(Zone.NEXT, Zone.PREV), zones)
        }
    }

    /** Фокус чтеца: у узлов разных страниц разные id (по одинаковому ExploreByTouchHelper событие не шлет); за голосом
     *  фокус не идет, за человеком идет; переход ведет на абзац с нужным местом, а не на первый. */
    @Test fun screenReaderFocusFollowsPersonNotVoice() {
        val ps = List(40) { "Абзац номер ${it + 1}. $long" }
        val doc = book(*ps.map { ParaKind.TEXT to it }.toTypedArray())
        withView(doc) { pv, bp ->
            val first = main { pv.nodeIds }.toSet()
            val n = main { pv.focusMoves }
            main { pv.turn(bp.next(pv.page!!), byVoice = true) }
            assertEquals("голос перелистнул и увел фокус", n, main { pv.focusMoves })
            assertTrue("id повторились", main { pv.nodeIds }.none { it in first })
            main { pv.page = bp.next(pv.page!!) }
            assertEquals(n + 1, main { pv.focusMoves })
            val p = main { pv.page }!!
            val inside = doc.chapters[0].paras.last { it.start < p.endOffset - 1 && it.start > p.startOffset }.start
            main { pv.focusAt(inside + 5) }
            assertEquals(inside, main { pv.focusTarget })
            main { pv.focusTarget = null; pv.focusAt(0) }
            assertNull("места нет на странице", main { pv.focusTarget })
        }
    }

    /** На паузе первый вход чтеца в текст попадает на читаемый абзац, дальше чтец ходит сам. */
    @Test fun firstEntryLandsOnReadParagraph() {
        val ps = List(6) { "Абзац номер ${it + 1}." }
        val doc = book(*ps.map { ParaKind.TEXT to it }.toTypedArray())
        withView(doc) { pv, _ ->
            val starts = doc.chapters[0].paras.map { it.start }
            fun focus(i: Int) = main { provider(pv).performAction(id(pv, i), AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null); pv.examined }
            main { pv.entry = starts[3] + 2 }
            assertEquals(starts[3], focus(0))
            assertEquals("второй вход уже без подмены", starts[0], focus(0))
            main { pv.entry = starts[3] }
            assertEquals("не с края: чтец ведет сам", starts[1], focus(1))
        }
    }

    /** Прямой переход чтеца к сноске в конце страницы не подменяется читаемым абзацем; узлы с действием нажимаются. */
    @Test fun entryLeavesNotesAlone() {
        val text = "Короткий текст[1]"
        val doc = book(ParaKind.TEXT to "Первый абзац.", ParaKind.TEXT to text, notes = mapOf(1 to listOf(NoteRef(text.length, "n1", "[1]"))))
        withView(doc) { pv, _ ->
            val note = main { pv.nodeIds.last() }; assertEquals(1, note % 2)
            main { pv.entry = 0; provider(pv).performAction(note, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
            assertNull("фокус увели со сноски на абзац", main { pv.examined })
            for (i in 0..2) assertTrue("узел $i не нажимается", node(pv, i).isClickable)
        }
    }

    /** Номера узлов идут от места в книге: на первом абзаце другой книги чтец еще не стоял. */
    @Test fun otherBookForgetsExamined() = withView(book(ParaKind.TEXT to "Первый абзац.")) { pv, bp ->
        main { provider(pv).performAction(pv.nodeIds.first(), AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
        assertEquals(0, main { pv.examined })
        val p = main { pv.page }
        main { pv.page = null; pv.book = null; pv.book = bp; pv.page = p }
        assertNull(main { pv.examined })
    }

    @Test fun accessibilityChecksPass() {
        accessibilityChecks()
        val note = "Абзац со сноской[1] посередине."
        withView(book(ParaKind.TITLE to "Глава первая", ParaKind.TEXT to long, ParaKind.TEXT to note,
            notes = mapOf(2 to listOf(NoteRef(note.indexOf("[1]") + 3, "n1", "[1]"))))) { _, _ ->
            onView(isAssignableFrom(PageView::class.java)).perform(click())
        }
    }

    @Test fun pronounceActionOnParagraphNode() {
        val text = "Мама мыла раму, кто-то пришёл."
        withView(book(ParaKind.TEXT to "Заголовок абзаца.", ParaKind.TEXT to text)) { pv, _ ->
            val start = "Заголовок абзаца.".length + 1
            assertNull("обработчика нет, а действие предложено", node(pv, 1).actionList.firstOrNull { it.id == R.id.reader_pronounce })
            var got: Pair<Int, List<IntRange>>? = null
            var pressed: Int? = null
            main { pv.onPronounce = { s, w -> got = s to w }; pv.onLongPress = { o, _, _ -> pressed = o } }
            val n = node(pv, 1)
            val act = n.actionList.firstOrNull { it.id == R.id.reader_pronounce }
            assertNotNull("нет действия Произношение", act)
            assertEquals(ctx.getString(R.string.reader_pronounce), act!!.label.toString())
            assertTrue(main { provider(pv).performAction(id(pv, 1), R.id.reader_pronounce, null) })
            assertEquals(start, got!!.first)
            assertEquals(listOf("Мама", "мыла", "раму", "кто-то", "пришёл"), got!!.second.map { text.substring(it.first - start, it.last - start + 1) })
            val click = n.actionList.first { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            assertEquals(ctx.getString(R.string.reader_read_from_here), click.label.toString())
            assertTrue(main { provider(pv).performAction(id(pv, 1), AccessibilityNodeInfo.ACTION_CLICK, null) })
            assertEquals(start, pressed)
        }
    }

    @Test fun imageParagraphOffsets() {
        val doc = book(ParaKind.TEXT to "Текст до картинки.", ParaKind.IMAGE to "", ParaKind.TEXT to "Текст после картинки.")
        val ps = doc.chapters[0].paras
        withView(doc) { pv, _ ->
            assertEquals(ctx.getString(R.string.book_illustration), node(pv, 1).text.toString())
            val img = bounds(pv, 1)
            assertEquals(ps[1].start, main { pv.offsetAt(img.exactCenterX(), img.exactCenterY()) })
            val next = bounds(pv, 2)
            assertEquals(ps[2].start, main { pv.offsetAt(pv.textLeft + 1f, next.top + 2f) })
            // голос читает "Иллюстрация." со смещением para.start: подсвечен весь абзац картинки
            main { pv.highlight(null, ps[1].start..ps[1].start) }
            val r = android.graphics.RectF(); main { pv.wordPath.computeBounds(r, true) }
            assertTrue("картинка не подсвечена: $r vs $img", r.height() > 0 && r.top >= img.top - 1 && r.bottom <= img.bottom + 1)
        }
    }

    /** Смена сцены: на странице "* * *", для чтеца узла нет, касание дает ее место, соседние абзацы не сдвинуты. */
    @Test fun sceneBreakShownAndSilent() {
        val doc = book(ParaKind.TEXT to "Текст до.", ParaKind.SCENE to "", ParaKind.TEXT to "Текст после.")
        val ps = doc.chapters[0].paras
        withView(doc) { pv, _ ->
            val cl = main { pv.chapterLayout }!!
            assertEquals("* * *", cl.layouts[1].text.toString())
            assertEquals(ps[1].start to 0, cl.modelOffset(1, 3) to cl.layoutOffset(1, ps[2].start))
            assertEquals(listOf("Текст до.", "Текст после."), (0 until node(pv, AccessibilityNodeProvider.HOST_VIEW_ID).childCount).map { node(pv, it).text.toString() })
            val before = bounds(pv, 0); val after = bounds(pv, 1)
            assertEquals(ps[1].start, main { pv.offsetAt(before.exactCenterX(), (before.bottom + after.top) / 2f) })
            assertEquals(ps[2].start, main { pv.offsetAt(pv.textLeft + 1f, after.top + 2f) })
        }
    }

    private val saga = List(3) { List(30) { long }.joinToString(" ") }

    private fun draw(pv: PageView): android.graphics.Bitmap = main {
        android.graphics.Bitmap.createBitmap(pv.width, pv.height, android.graphics.Bitmap.Config.ARGB_8888).also { pv.draw(android.graphics.Canvas(it)) }
    }

    private fun relayout(pv: PageView, bp: BookPages, anchor: Int): Page {
        main { bp.anchor = anchor; bp.relayout(pv.textWidth, pv.textHeight) }
        val p = awaitPage(bp, anchor)
        main { pv.page = p }
        return p
    }

    @Test fun themeChangeKeepsAnchor() {
        val doc = book(*saga.map { ParaKind.TEXT to it }.toTypedArray())
        withView(doc) { pv, bp ->
            val mid = doc.length / 2
            val before = relayout(pv, bp, mid)
            assertTrue(mid in before.startOffset until before.endOffset)
            prefs.theme = ReaderTheme.BLACK
            assertEquals(ReaderTheme.BLACK.bg, draw(pv).getPixel(1, 1))
            prefs.theme = ReaderTheme.LARGE  // другой размер и межстрочный: страницы другие
            val after = relayout(pv, bp, mid)
            assertTrue("якорь $mid вне страницы $after", mid in after.startOffset until after.endOffset)
            assertTrue("страница не изменилась", after.endOffset - after.startOffset < before.endOffset - before.startOffset)
            assertEquals(ReaderTheme.LARGE.bg, draw(pv).getPixel(1, 1))
        }
    }

    @Test fun themeColorChangeDropsPictureCache() {
        withView(book(ParaKind.TEXT to long)) { pv, _ ->
            prefs.theme = ReaderTheme.WHITE
            val a = draw(pv); prefs.theme = ReaderTheme.BLACK; val b = draw(pv)
            fun dark(bm: android.graphics.Bitmap) = (0 until bm.height step 3).sumOf { y -> (0 until bm.width step 3).count { x -> bm.getPixel(x, y) == 0xFFC8C8C8.toInt() } }
            val na = dark(a); val nb = dark(b)
            assertTrue("ночной текст не перерисован: $na против $nb", nb > 50 && nb > 5 * na)
        }
    }

    @Test fun marginsChangeRelayout() {
        val doc = book(*saga.map { ParaKind.TEXT to it }.toTypedArray())
        withView(doc) { pv, bp ->
            val mid = doc.length / 2
            val h0 = main { pv.textHeight }
            val first = relayout(pv, bp, 0)
            prefs.marginTopDp = 64; prefs.marginBottomDp = 64
            assertTrue(main { pv.textHeight } < h0)
            assertEquals(prefs.marginTopDp * ctx.resources.displayMetrics.density, main { pv.textTop }.toFloat(), 1f)
            val firstAfter = relayout(pv, bp, 0)
            assertTrue("страница не стала короче: $first -> $firstAfter", firstAfter.endOffset < first.endOffset)
            val after = relayout(pv, bp, mid)
            assertTrue("якорь вне страницы", mid in after.startOffset until after.endOffset)
        }
    }

    @Test fun cutoutShiftsText() {
        withView(book(ParaKind.TEXT to long)) { pv, _ ->
            val l0 = main { pv.textLeft }; val t0 = main { pv.textTop }; val w0 = main { pv.textWidth }; val h0 = main { pv.textHeight }
            main { pv.setCutout(10, 20, 30, 40) }
            assertEquals(l0 + 10, main { pv.textLeft }); assertEquals(t0 + 20, main { pv.textTop })
            assertEquals(w0 - 40, main { pv.textWidth }); assertEquals(h0 - 60, main { pv.textHeight })
            main { pv.setCutout(null) }
            assertEquals(w0, main { pv.textWidth })
        }
    }

    @Test fun tapZonesMirroredSwapsPrevNext() {
        withView(book(ParaKind.TEXT to long)) { pv, _ ->
            val zones = ArrayList<Zone>()
            main { pv.onZone = { zones += it } }
            val y = pv.height / 2f; val l = pv.width * 0.1f; val r = pv.width * 0.9f
            tap(pv, l, y); tap(pv, r, y)
            assertEquals(listOf(Zone.PREV, Zone.NEXT), zones)
            prefs.tapZonesMirrored = true; zones.clear()
            tap(pv, l, y); tap(pv, r, y); tap(pv, pv.width / 2f, y)
            assertEquals(listOf(Zone.NEXT, Zone.PREV, Zone.CENTER), zones)
        }
    }

    /** Бока на выбор: оба вперед, ничего, уже; середину забирает хозяин, а Enter и двойной тап чтеца по-прежнему читают. */
    /** Касание вслед за листанием и у края стекла - случайное; кнопки возвращает только законченное движение вверх, длинное и не от края. */
    @Test fun strayTouches() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        val stray = ArrayList<Boolean>(); val swipes = ArrayList<Boolean>(); val dp = pv.resources.displayMetrics.density
        main { pv.onTapCenter = { _, _ -> stray += pv.stray; true }; pv.onZone = {}; pv.onMiddleSwipe = { swipes += it } }
        val x = pv.width / 2f; val y = pv.height / 2f
        fun said(why: String, want: Boolean) { assertEquals(why, listOf(want), stray.toList()); stray.clear() }
        tap(pv, x, y); said("просто касание", false)
        tap(pv, pv.width * 0.9f, y); tap(pv, x, y); said("листают подряд", true)
        Thread.sleep(500L + prefs.turnMs); tap(pv, x, y); said("листать кончили", false)
        prefs.tapSides = TapSides.CENTER; tap(pv, 10 * dp, y); said("ладонь у края", true); tap(pv, 40 * dp, y); said("бок", false)
        tap(pv, x, pv.height - 10 * dp); said("нижний край", true)
        /** Палец от [from] до [to], потом [last]. */
        fun stroke(from: Float, to: Float, last: Int = MotionEvent.ACTION_UP, side: Float = 0f) = main {
            val t = SystemClock.uptimeMillis()
            fun send(i: Int, act: Int, k: Float) = MotionEvent.obtain(t, t + i * 15, act, x + side * k, from + (to - from) * k, 0).let { pv.dispatchTouchEvent(it); it.recycle() }
            send(0, MotionEvent.ACTION_DOWN, 0f); for (i in 1..10) send(i, MotionEvent.ACTION_MOVE, i / 10f)
            if (last == MotionEvent.ACTION_UP) assertTrue("палец еще на стекле", swipes.isEmpty())
            send(11, last, 1f)
        }
        stroke(y, y - 80 * dp); assertTrue("коротко", swipes.isEmpty())
        stroke(y, y - 150 * dp, MotionEvent.ACTION_CANCEL); assertTrue("жест забрала система", swipes.isEmpty())
        stroke(y, y - 150 * dp, side = 100 * dp); assertTrue("наискось", swipes.isEmpty())
        stroke(pv.height - 20 * dp, y); assertTrue("от нижнего края", swipes.isEmpty())
        stroke(y, y - 150 * dp); assertEquals(listOf(false), swipes.toList()); swipes.clear()
        main { val t = SystemClock.uptimeMillis(); for ((i, k) in listOf(0f, 0.5f, 1f, 0.3f, 0.3f).withIndex()) MotionEvent.obtain(t, t + i * 15, when (i) { 0 -> MotionEvent.ACTION_DOWN; 4 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }, x, y - 150 * dp * k, 0).let { pv.dispatchTouchEvent(it); it.recycle() } }
        assertTrue("палец вернулся", swipes.isEmpty())
    }

    @Test fun tapsAsChosen() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        val zones = ArrayList<Zone>(); var own = 0
        main { pv.onZone = { zones += it } }
        val y = pv.height / 2f
        fun taps(vararg x: Float): List<Zone> { zones.clear(); for (k in x) tap(pv, pv.width * k, y); return zones.toList() }
        prefs.tapSides = TapSides.FORWARD; prefs.tapZonesMirrored = true; assertEquals(listOf(Zone.NEXT, Zone.NEXT), taps(0.1f, 0.9f))
        prefs.tapSides = TapSides.NOTHING; assertEquals(listOf(Zone.CENTER), taps(0.1f, 0.5f, 0.9f))
        prefs.tapSides = TapSides.CENTER; assertEquals(listOf(Zone.CENTER, Zone.CENTER, Zone.CENTER), taps(0.1f, 0.5f, 0.9f))
        prefs.tapSides = TapSides.TURN; prefs.tapZonesMirrored = false; assertEquals(listOf(Zone.PREV, Zone.NEXT), taps(0.3f, 0.7f))
        prefs.tapEdge = 4; assertEquals(listOf(Zone.PREV, Zone.CENTER, Zone.CENTER, Zone.NEXT), taps(0.2f, 0.3f, 0.7f, 0.8f))
        fun high(vararg k: Float): List<Zone> { zones.clear(); for (v in k) for (x in listOf(0.1f, 0.5f, 0.9f)) tap(pv, pv.width * x, pv.height * v); return zones.toList() }
        val plain = listOf(Zone.PREV, Zone.CENTER, Zone.NEXT)
        assertEquals("полос нет, как раньше", plain + plain, high(0.05f, 0.95f))
        prefs.tapBottom = TapBand.NEXT; assertEquals(List(3) { Zone.NEXT }, high(0.8f)); assertEquals("выше полосы и вверху - как было", plain + plain, high(0.7f, 0.05f))
        prefs.tapTop = TapBand.PREV; assertEquals(List(3) { Zone.PREV } + plain, high(0.2f, 0.3f))
        prefs.tapBand = 5; assertEquals("полосы ниже", plain + plain, high(0.22f, 0.78f)); prefs.tapBand = 3; assertEquals(List(3) { Zone.PREV } + List(3) { Zone.NEXT }, high(0.3f, 0.7f))
        prefs.tapBottom = TapBand.CENTER; assertEquals("бока низа - середина", List(3) { Zone.CENTER }, high(0.9f))
        main { pv.onTop = { true } }; Thread.sleep(500); assertEquals("верх возвращает шапку", emptyList<Zone>(), high(0.05f)); main { pv.onTop = { false } }
        prefs.tapBottom = TapBand.SAME; prefs.tapTop = TapBand.SAME; prefs.tapBand = 4
        main { pv.onTapCenter = { _, _ -> own++; true } }; assertEquals(emptyList<Zone>(), taps(0.5f)); assertEquals(1, own)
        main { pv.performClick() }; assertEquals(listOf(Zone.CENTER), zones.toList()); assertEquals(1, own)
    }

    /** Свое время удержания: срабатывает к сроку и один раз, остаток касания ничей; сдвиг и быстрый тап его отменяют. */
    @Test fun ownHoldTime() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        val zones = ArrayList<Zone>(); val held = ArrayList<Long>(); var down = 0L
        main { pv.onZone = { zones += it }; pv.onLongPress = { _, _, _ -> held += SystemClock.uptimeMillis() - down } }
        val x = pv.width / 2f; val y = main { (0 until pv.height step 10).first { pv.textAt(x, it.toFloat()) != null } + 5f }
        fun send(act: Int, dy: Float = 0f) = main { val t = SystemClock.uptimeMillis(); if (act == MotionEvent.ACTION_DOWN) down = t; MotionEvent.obtain(down, t, act, x, y + dy, 0).run { pv.dispatchTouchEvent(this); recycle() } }
        prefs.holdMs = 200
        send(MotionEvent.ACTION_DOWN); Thread.sleep(320); assertEquals(1, held.size); assertTrue("${held[0]}", held[0] in 200..320)
        send(MotionEvent.ACTION_MOVE, 90 * ctx.resources.displayMetrics.density); send(MotionEvent.ACTION_UP); Thread.sleep(600); assertEquals(1, held.size); assertTrue(zones.isEmpty())
        send(MotionEvent.ACTION_DOWN); Thread.sleep(50); send(MotionEvent.ACTION_UP); Thread.sleep(400); assertEquals(1, held.size); assertEquals(listOf(Zone.CENTER), zones.toList())
        send(MotionEvent.ACTION_DOWN); send(MotionEvent.ACTION_MOVE, 60 * ctx.resources.displayMetrics.density); Thread.sleep(400); send(MotionEvent.ACTION_UP); assertEquals("вели палец", 1, held.size)
        prefs.holdMs = 1500; send(MotionEvent.ACTION_DOWN); Thread.sleep(900); assertEquals("дольше системного", 1, held.size); send(MotionEvent.ACTION_CANCEL)
        prefs.holdMs = 0; send(MotionEvent.ACTION_DOWN); Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout() + 300L); assertEquals("как в телефоне", 2, held.size); send(MotionEvent.ACTION_UP)
    }

    /** Выделение: удержанное слово, тем же пальцем по словам, маркером по буквам; касание мимо только снимает. */
    @Test fun selectsByFinger() = selects(hold = 200)
    /** То же с удержанием телефона: его ведет GestureDetector, и движения после срабатывания он глотает. */
    @Test fun selectsByPhoneHold() = selects(hold = 0)
    private fun selects(hold: Int) = run { prefs.hyphenation = Hyphenation.NONE /* у слова на двух строках середина рамки не в нем */; prefs.holdMs = hold }.let { withView(book(ParaKind.TEXT to "$long. ".repeat(3).trim(), ParaKind.TEXT to "Второй абзац.")) { pv, _ ->
        val dp = ctx.resources.displayMetrics.density; val text = "$long. ".repeat(3).trim() + "\nВторой абзац."
        val zones = ArrayList<Zone>(); val said = ArrayList<Pair<IntRange?, Boolean>>(); var other = 0; var down = 0L
        main { pv.onZone = { zones += it }; pv.onLongPress = { at, _, _ -> pv.select(at) }; pv.onSelect = { r, done -> said += r to done }
            pv.pinches = { true }; pv.onPinch = { other++ }; pv.onEdgeSwipe = { other++ }; pv.onMiddleSwipe = { other++ } }
        fun box(r: IntRange) = main { pv.highlight(null, r); android.graphics.RectF().also { pv.wordPath.computeBounds(it, true); pv.highlight(null, null) } }
        fun of(w: String) = text.indexOf(w).let { it until it + w.length }
        fun send(act: Int, x: Float, y: Float) = main { val t = SystemClock.uptimeMillis(); if (act == MotionEvent.ACTION_DOWN) down = t; MotionEvent.obtain(down, t, act, x, y, 0).run { pv.dispatchTouchEvent(this); recycle() } }
        val word = of("неторопливо"); val b = box(word); val far = of("провинциального"); val f = box(far)
        send(MotionEvent.ACTION_DOWN, b.centerX(), b.centerY()); Thread.sleep(if (hold > 0) 320L else android.view.ViewConfiguration.getLongPressTimeout() + 300L)
        assertEquals("слово под пальцем", word, main { pv.selection }); assertEquals(listOf(word to false), said.toList())
        send(MotionEvent.ACTION_MOVE, f.centerX(), f.centerY()); assertEquals("вперед по словам", word.first..far.last, main { pv.selection })
        val back = of("Ржевский"); val k = box(back); send(MotionEvent.ACTION_MOVE, k.centerX(), k.centerY()); assertEquals("назад по словам", back.first..word.last, main { pv.selection })
        send(MotionEvent.ACTION_MOVE, f.centerX(), f.centerY()); send(MotionEvent.ACTION_UP, f.centerX(), f.centerY())
        assertEquals("палец сняли", word.first..far.last to true, said.last())
        assertFalse(main { pv.selectPath.isEmpty }); assertTrue(main { pv.selectionRect()!! }.let { it.top <= b.top && it.bottom > f.bottom })

        val h = main { pv.handle(true)!! }; val target = of("судьбы").first + 3; val t = box(target..target)
        send(MotionEvent.ACTION_DOWN, h.centerX(), h.centerY()); assertEquals("взяли маркер", word.first..far.last, main { pv.selection })
        send(MotionEvent.ACTION_MOVE, h.centerX() + t.left - f.right, h.centerY() + t.centerY() - f.centerY()); assertEquals("по буквам", word.first until target, main { pv.selection })
        val over = box(0..0); send(MotionEvent.ACTION_MOVE, h.centerX() + over.left - f.right, h.centerY() + over.centerY() - f.centerY()); assertEquals("через второй маркер", 0 until word.first, main { pv.selection })
        send(MotionEvent.ACTION_MOVE, h.centerX(), h.centerY()); assertEquals("и обратно", word.first..far.last, main { pv.selection })
        send(MotionEvent.ACTION_UP, h.centerX(), h.centerY())

        main { // щипок и край с яркостью
            fun two(act: Int, n: Int, apart: Float) = SystemClock.uptimeMillis().let { at -> MotionEvent.obtain(at, at, act, n, Array(n) { i -> MotionEvent.PointerProperties().apply { id = i } }, Array(n) { i -> MotionEvent.PointerCoords().apply { x = pv.width / 2f + i * apart; y = pv.height * 0.7f; pressure = 1f; size = 1f } }, 0, 0, 1f, 1f, 0, 0, 0, 0).let { pv.dispatchTouchEvent(it); it.recycle() } }
            two(MotionEvent.ACTION_DOWN, 1, 0f); val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            two(MotionEvent.ACTION_POINTER_DOWN or second, 2, 40 * dp); two(MotionEvent.ACTION_MOVE, 2, 120 * dp); two(MotionEvent.ACTION_POINTER_UP or second, 2, 120 * dp); two(MotionEvent.ACTION_CANCEL, 1, 0f)
        }
        send(MotionEvent.ACTION_DOWN, 4f, pv.height * 0.1f); for (i in 1..5) send(MotionEvent.ACTION_MOVE, 4f, pv.height * 0.1f + i * 15 * dp); send(MotionEvent.ACTION_CANCEL, 4f, pv.height * 0.2f)
        assertEquals("ни щипка, ни яркости", 0, other); assertNotNull(main { pv.selection })
        for (x in listOf(0.05f, 0.5f)) { main { if (pv.selection == null) pv.select(word.first) }; tap(pv, pv.width * x, pv.height * 0.8f); assertNull(main { pv.selection }); assertEquals(null to true, said.last()) }
        assertTrue("касание мимо не листает и не играет: $zones", zones.isEmpty()); assertTrue(main { pv.selectPath.isEmpty })
        tap(pv, pv.width * 0.5f, pv.height * 0.8f); assertEquals("дальше обычное касание", listOf(Zone.CENTER), zones.toList())
    } }

    /** Маркер держат у низа - страницы идут одна за другой, у верха - назад; следующей еще нет - выделение цело, просят снова. */
    @Test fun edgeTurnsWhileSelecting() = withView(book(*Array(60) { ParaKind.TEXT to "$long." })) { pv, bp ->
        val asked = ArrayList<Pair<Zone, Long>>(); var ready = true; var down = 0L
        main { pv.onEdge = { z -> asked += z to SystemClock.uptimeMillis(); if (ready) pv.page = (if (z == Zone.NEXT) bp.next(pv.page!!) else bp.prev(pv.page!!))!!; true } }
        fun send(act: Int, x: Float, y: Float) = main { val t = SystemClock.uptimeMillis(); if (act == MotionEvent.ACTION_DOWN) down = t; MotionEvent.obtain(down, t, act, x, y, 0).run { pv.dispatchTouchEvent(this); recycle() } }
        val first = main { pv.page }!!
        main { pv.select(5) }; val start = main { pv.selection }!!.first
        val h = main { pv.handle(true)!! }; val x = pv.width / 2f; val low = pv.height - 4f
        send(MotionEvent.ACTION_DOWN, h.centerX(), h.centerY()); send(MotionEvent.ACTION_MOVE, x, low); val t = SystemClock.uptimeMillis()
        assertTrue("до низа страницы", main { pv.selection }!!.last in first.endOffset - 60 until first.endOffset)
        Thread.sleep(1800); val two = asked.toList()
        assertEquals("$two", 2, two.size); assertTrue("${two[0].second - t}", two[0].second - t in 550..800); assertTrue(two[1].second - two[0].second in 850..1100)
        val now = main { pv.page }!!; assertTrue(now.startOffset > first.endOffset); assertEquals(start, main { pv.selection }!!.first); assertTrue("тянется до новой страницы", main { pv.selection }!!.last in now.startOffset until now.endOffset)
        assertNull("начало осталось на прежней", main { pv.handle(false) })
        ready = false; val kept = main { pv.selection }; Thread.sleep(1900); assertEquals("еще не сверстана", 4, asked.size); assertEquals(kept, main { pv.selection })
        ready = true; send(MotionEvent.ACTION_MOVE, x, pv.height / 2f); Thread.sleep(1000); assertEquals("ушли от края", 4, asked.size)
        send(MotionEvent.ACTION_MOVE, x, 4f); Thread.sleep(750); assertEquals(Zone.PREV, asked.last().first); assertEquals(5, asked.size)
        send(MotionEvent.ACTION_UP, x, 4f); Thread.sleep(1000); assertEquals("палец сняли", 5, asked.size)
    }

    /** Конец строки, разорванной переносом: маркер захватывает и последнюю букву. */
    @Test fun selectsToHyphen() {
        assumeTrue(Hyphens.rules("ru") != null)
        prefs.hyphenation = Hyphenation.FULL; prefs.marginDp = 60
        val text = "Достопримечательности приморского городка запоминаются путешественникам. ".repeat(5).trim()
        withView(book(ParaKind.TEXT to text)) { pv, _ ->
            val l = main { pv.chapterLayout }!!.layouts[0]
            val line = (0 until l.lineCount - 1).first { l.getLineEnd(it).let { e -> text[e - 1].isLetter() && text[e].isLetter() } }; val end = l.getLineEnd(line)
            main { pv.select(l.getLineStart(line) + 1) }; val h = main { pv.handle(true)!! }; val t = SystemClock.uptimeMillis()
            val y = pv.textTop + (l.getLineTop(line) + l.getLineBottom(line)) / 2f + h.centerY() - h.top
            main { for ((a, x) in listOf(MotionEvent.ACTION_DOWN to h.centerX(), MotionEvent.ACTION_MOVE to pv.width - 5f, MotionEvent.ACTION_UP to pv.width - 5f)) MotionEvent.obtain(t, t + 20, a, x, if (a == MotionEvent.ACTION_DOWN) h.centerY() else y, 0).run { pv.dispatchTouchEvent(this); recycle() } }
            assertEquals("${text.substring(end - 5, end)}|", end - 1, main { pv.selection }!!.last)
        }
    }

    @Test fun contrastThemeOutlineHighlight() {
        val doc = book(ParaKind.TEXT to long)
        withView(doc) { pv, _ ->
            main { pv.highlight(0..20, 5..10) }
            draw(pv)
            assertEquals(android.graphics.Paint.Style.FILL, main { pv.fill.style })
            prefs.theme = ReaderTheme.CONTRAST
            val bmp = draw(pv)
            assertEquals(android.graphics.Paint.Style.STROKE, main { pv.fill.style })
            assertEquals(0xFF000000.toInt(), main { pv.fill.color })
            val grays = (0 until bmp.height step 2).sumOf { y -> (0 until bmp.width step 2).count { x ->
                val c = bmp.getPixel(x, y); val r = android.graphics.Color.red(c); r in 60..200 && r == android.graphics.Color.green(c) && r == android.graphics.Color.blue(c) } }
            Log.i("PageViewTest", "серых пикселей в контрасте (сглаживание краев): $grays")
        }
    }

    /** Сила подсветки: заливка слабее и обычная, сверху рамка, или только черта под строкой; сменили - фигура другая без нового места. */
    @Test fun markingStrength() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        prefs.theme = ReaderTheme.WHITE; prefs.highlightDay = 3; prefs.highlightNight = 3
        main { pv.highlight(0..60, 5..10) }
        fun box() = main { android.graphics.RectF().also { pv.wordPath.computeBounds(it, true) } }
        // у самого верха строки букв нет
        fun top() = draw(pv).let { b -> val r = box(); b.getPixel(r.centerX().toInt(), (r.top + 1.5f).toInt()) }
        val normal = top(); val full = box(); assertNotEquals("заливка", ReaderTheme.WHITE.bg, normal)
        prefs.markingDay = Marking.WEAK; val weak = top(); assertTrue("бледнее", luminance(weak) > luminance(normal)); assertNotEquals(ReaderTheme.WHITE.bg, weak)
        prefs.markingDay = Marking.STRONG; val b = draw(pv); val r = box()
        assertEquals("рамка", readableColor(HIGHLIGHT_COLORS[3], ReaderTheme.WHITE.bg), b.getPixel(r.centerX().toInt(), r.top.toInt()))
        prefs.markingDay = Marking.LINE; draw(pv); val line = box()
        assertTrue("черта внизу строки: $line из $full", line.height() < full.height() / 3 && line.top > full.centerY()); assertEquals(full.left, line.left, 1f)
        assertEquals(readableColor(HIGHLIGHT_COLORS[3], ReaderTheme.WHITE.bg), draw(pv).getPixel(line.left.toInt() + 1, line.bottom.toInt() - 1))
        prefs.theme = ReaderTheme.CONTRAST; draw(pv); assertEquals(line, box())
        prefs.markingDay = Marking.NORMAL; draw(pv); assertEquals(full, box())
    }

    /** Без цвета: на светлой странице фраза темнее фона, на темной светлее; у темных тем и цвет, и сила свои. */
    @Test fun markingByDayAndNight() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        prefs.highlightDay = HIGHLIGHT_PLAIN; prefs.highlightNight = HIGHLIGHT_PLAIN
        main { pv.highlight(0..60, null) }
        fun top() = draw(pv).let { b -> val r = main { android.graphics.RectF().also { pv.sentencePath.computeBounds(it, true) } }; b.getPixel(r.centerX().toInt(), (r.top + 1.5f).toInt()) }
        fun gray(c: Int) = maxOf(android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)) - minOf(android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)) < 4
        prefs.theme = ReaderTheme.WHITE; val day = top(); assertTrue("день %06X".format(day), gray(day) && luminance(day) < luminance(ReaderTheme.WHITE.bg))
        prefs.theme = ReaderTheme.BLACK; val night = top(); assertTrue("ночь %06X".format(night), gray(night) && luminance(night) > luminance(ReaderTheme.BLACK.bg))
        prefs.markingNight = Marking.WEAK; assertTrue("ночью слабее", luminance(top()) < luminance(night))
        prefs.highlightNight = 4; val red = top(); assertFalse("ночью красная %06X".format(red), gray(red))
        prefs.theme = ReaderTheme.WHITE; assertEquals("день прежний", day, top())
    }

    /** Выделение выбранного цвета, у светлых и темных тем свое; само - синее, в контрасте цветом текста. */
    @Test fun selectionColor() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        prefs.highlight = false; prefs.highlightDay = 2   // от телефона подсветка бывает синей, тогда выделение само оранжевое
        main { pv.select(0) }
        fun top(t: ReaderTheme): Int { prefs.theme = t; return draw(pv).let { b -> val r = main { android.graphics.RectF().also { pv.selectPath.computeBounds(it, true) } }; b.getPixel(r.centerX().toInt(), (r.top + 1.5f).toInt()) } }
        fun red(c: Int) = android.graphics.Color.red(c) > android.graphics.Color.blue(c) + 20
        val auto = top(ReaderTheme.WHITE); assertTrue("сам синий %06X".format(auto), android.graphics.Color.blue(auto) > android.graphics.Color.red(auto) + 20)
        prefs.selectDay = 4; prefs.selectNight = 1
        assertTrue(red(top(ReaderTheme.WHITE))); assertTrue(red(top(ReaderTheme.BLACK))); assertTrue("и в контрасте", red(top(ReaderTheme.CONTRAST)))
        for (t in listOf(ReaderTheme.WHITE, ReaderTheme.PAPER, ReaderTheme.SEPIA, ReaderTheme.BLACK)) for (i in 0..HIGHLIGHT_PLAIN) { prefs.selectDay = i; prefs.selectNight = i; assertTrue("$t $i", contrast(top(t), t.text) >= 4.5) }
    }

    /** Своя тема: фон, текст и подсветка ее, выбранный для других тем цвет подсветки не действует. */
    @Test fun ownThemeOnPage() = withView(book(ParaKind.TEXT to long)) { pv, _ ->
        prefs.theme = ReaderTheme.OWN; prefs.ownBg = 0xFF000000.toInt(); prefs.ownText = 0xFF00FF00.toInt(); prefs.ownMark = 0xFFFF0000.toInt(); prefs.highlightDay = 3; prefs.highlightNight = 3
        main { pv.highlight(0..60, 5..10) }
        fun reds(b: Bitmap, box: android.graphics.RectF) = b.getPixel(box.centerX().toInt(), (box.top + 1.5f).toInt())
        val b = draw(pv); val box = main { android.graphics.RectF().also { pv.wordPath.computeBounds(it, true) } }
        assertEquals(prefs.ownBg, b.getPixel(1, 1))
        reds(b, box).let { assertTrue("подсветка красная: %06X".format(it), android.graphics.Color.red(it) > 60 && android.graphics.Color.blue(it) < 10 && android.graphics.Color.green(it) < 10) }
        assertTrue("зеленых букв нет", (0 until b.height step 2).any { y -> (0 until b.width).any { x -> b.getPixel(x, y) == prefs.ownText } })
    }

    @Test fun talkBackTextHasNoNbsp() {
        withView(book(ParaKind.TEXT to "Я и ты — вместе с ним.")) { pv, _ ->
            assertFalse(node(pv, 0).text.toString().contains('\u00A0'))
            assertEquals("Я и ты — вместе с ним.", node(pv, 0).text.toString())
        }
    }

    @Test fun localeFromBook() {
        withView(book(ParaKind.TEXT to "Добрий день, як справи?", lang = "uk")) { pv, _ ->
            assertEquals("uk", main { pv.chapterLayout }!!.layouts[0].paint.textLocale.language)
        }
    }

    private fun <T> withImages(imgs: Map<String, Triple<Int, Int, Int>>, png: Boolean = false, f: (BookImageSource) -> T): T {
        val file = imageFb2(ctx, imgs, png)
        try { return BookImageSource(file).use(f) } finally { file.delete() }
    }

    /** Пока картинка грузится (источник занят другим потоком), на ее месте рамка того же размера; главный поток не
     *  ждет. Картинка без размеров - заглушка в одну строку. Ночью картинка притушена. */
    @Test fun placeholderSameHeightAsImage() = withImages(mapOf("r" to Triple(300, 200, RED))) { src ->
        prefs.theme = ReaderTheme.WHITE
        val hold = CountDownLatch(1); val held = CountDownLatch(1)
        val holder = Thread { synchronized(src) { held.countDown(); hold.await() } }
        withView(docOf("Текст до.", ImageRef("#r", "Карта"), ImageRef("#нет", ""), "Текст после."), images = src,
            before = { holder.start(); held.await() }) { pv, _ ->
            val cl = main { pv.chapterLayout }!!
            val box = cl.image(1)!!
            val b0 = bounds(pv, 1); val page = main { pv.page }
            assertEquals(box.h + 2 * cl.imagePad, b0.height())
            fun center() = draw(pv).getPixel(b0.centerX(), b0.top + cl.imagePad + box.h / 4)
            fun red(c: Int) = android.graphics.Color.red(c) > 200 && android.graphics.Color.green(c) < 60
            assertFalse("картинка нарисована, хотя источник занят", red(center()))
            hold.countDown()
            val end = System.currentTimeMillis() + 5000
            while (!red(center()) && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue("картинка не появилась", red(center()))
            assertEquals(b0, bounds(pv, 1)); assertEquals(page, main { pv.page })
            assertNull(cl.image(2))
            assertEquals(cl.layouts[2].getLineBottom(0).toFloat(), bounds(pv, 2).height().toFloat(), 1f)
            prefs.theme = ReaderTheme.BLACK
            val dim = android.graphics.Color.red(center())
            assertTrue("ночью не притушено: $dim", dim in 190..235)
            prefs.dimImagesAtNight = false
            assertTrue(android.graphics.Color.red(center()) > 245)
        }
    }

    /** Прозрачный чертеж ночью: под ним светлая бумага, черные линии видны, все вместе притушено. Днем подложки нет. */
    @Test fun transparentImageGetsPaperAtNight() {
        val b = android.graphics.Bitmap.createBitmap(300, 200, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(b).drawRect(0f, 0f, 300f, 100f, android.graphics.Paint().apply { color = android.graphics.Color.BLACK })
        val png = java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val file = File.createTempFile("pages", ".fb2", ctx.cacheDir)
        file.writeText("<FictionBook><body/><binary id=\"a\">${android.util.Base64.encodeToString(png, android.util.Base64.DEFAULT)}</binary></FictionBook>")
        try {
            BookImageSource(file).use { src ->
                prefs.theme = ReaderTheme.BLACK
                withView(docOf("Текст.", ImageRef("#a", "")), images = src) { pv, bp ->
                    val end = System.currentTimeMillis() + 5000
                    while (main { bp.bitmap(pv.chapterLayout!!.image(1)!!) } == null && System.currentTimeMillis() < end) Thread.sleep(20)
                    val r = bounds(pv, 1)
                    fun lum(part: Float) = android.graphics.Color.red(draw(pv).getPixel(r.centerX(), (r.top + r.height() * part).toInt()))
                    assertTrue("линия не черная: ${lum(0.25f)}", lum(0.25f) < 20)
                    assertTrue("подложки нет или она не притушена: ${lum(0.75f)}", lum(0.75f) in 200..230)
                    prefs.dimImagesAtNight = false
                    assertEquals(255, lum(0.75f))
                }
            }
        } finally { file.delete() }
    }

    /** Книга из файла: картинка внутри фразы встает за целым абзацем, украшение видно без узла TalkBack, SVG - строка с подписью. */
    @Test fun imageInsideParagraph() {
        fun enc(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.DEFAULT)
        fun png(w: Int, h: Int) = java.io.ByteArrayOutputStream().also { o -> Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(RED) }.compress(Bitmap.CompressFormat.PNG, 100, o) }.toByteArray()
        val f = File.createTempFile("inpara", ".fb2", ctx.cacheDir)
        try {
            f.writeText("""<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description/><body><section><p>Герб <image l:href="#a" alt="Лев"/>рода и <image l:href="#s"/>девиз.</p><p><image l:href="#v" alt="Схема дома"/></p><p>Конец.</p></section></body>
                <binary id="a">${enc(png(300, 200))}</binary><binary id="s">${enc(png(40, 40))}</binary><binary id="v">${enc("<svg/>".toByteArray())}</binary></FictionBook>""")
            val doc = ru.kost.ruvoice.book.BookParser.parse(f.readBytes(), f.name)
            BookImageSource(f).use { src -> withView(doc, images = src) { pv, _ ->
                val cl = main { pv.chapterLayout }!!
                assertEquals(listOf("Герб рода и девиз.", "Иллюстрация: Лев", "Иллюстрация", "Иллюстрация: Схема дома", "Конец.").map { it.replace("Иллюстрация", ctx.getString(R.string.book_illustration)) }, cl.layouts.map { it.text.toString() })
                assertEquals(listOf(false, true, true, false, false), cl.paras.indices.map { cl.image(it) != null })
                (40 * ctx.resources.displayMetrics.density).toInt().let { assertEquals(it to it, cl.image(2)!!.let { b -> b.w to b.h }) }
                assertTrue("картинка не под текстом", bounds(pv, 1).top >= bounds(pv, 0).bottom)
                val texts = (0 until 4).map { node(pv, it).text.toString() }
                assertEquals(listOf("Герб рода и девиз.", ctx.getString(R.string.reader_image_alt, "Лев"), ctx.getString(R.string.reader_image_alt, "Схема дома"), "Конец."), texts)
            } }
        } finally { f.delete() }
    }

    @Test fun imageNodeHasAlt() {
        val doc = docOf("Текст.", ImageRef("#a", "Карта острова"), ImageRef("#b", "img_12"))
        withView(doc) { pv, _ ->
            assertEquals(ctx.getString(R.string.reader_image_alt, "Карта острова"), node(pv, 1).text.toString())
            assertEquals(ctx.getString(R.string.book_illustration), node(pv, 2).text.toString())
            val click = node(pv, 1).actionList.first { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            assertEquals(ctx.getString(R.string.reader_open_image), click.label.toString())
            var got: ImageRef? = null
            main { pv.onImage = { got = it } }
            assertTrue(main { provider(pv).performAction(id(pv, 1), AccessibilityNodeInfo.ACTION_CLICK, null) })
            assertEquals(ImageRef("#a", "Карта острова"), got)
            val read = node(pv, 1).actionList.firstOrNull { it.id == R.id.reader_read_here }
            assertEquals(ctx.getString(R.string.reader_read_from_here), read?.label?.toString())
            var pressed: Int? = null
            main { pv.onLongPress = { o, _, _ -> pressed = o } }
            assertTrue(main { provider(pv).performAction(id(pv, 1), R.id.reader_read_here, null) })
            assertEquals(doc.chapters[0].paras[1].start, pressed)
        }
    }

    /** Касание картинки в средней трети открывает ее; середина вне картинки - CENTER, боковая треть листает. */
    @Test fun tapOnImageOpensIt() = withImages(mapOf("a" to Triple(300, 200, RED))) { src ->
        withView(docOf("Текст до.", ImageRef("#a", ""), "Текст после."), images = src) { pv, _ ->
            val got = ArrayList<ImageRef>(); val zones = ArrayList<Zone>()
            main { pv.onImage = { got += it }; pv.onZone = { zones += it } }
            val img = bounds(pv, 1); val after = bounds(pv, 2)
            tap(pv, pv.width / 2f, img.exactCenterY())
            assertEquals(listOf(ImageRef("#a", "")), got); assertTrue(zones.isEmpty())
            tap(pv, pv.width / 2f, after.exactCenterY())
            tap(pv, pv.width * 0.1f, img.exactCenterY())
            assertEquals(listOf(Zone.CENTER, Zone.PREV), zones); assertEquals(1, got.size)
        }
    }

    /** Две страницы с PNG во весь экран (ARGB): заготовка второй не вытесняет картинку первой, повторных декодов нет. */
    @Test fun prepareKeepsCurrentImage() = withImages(mapOf("a" to Triple(1000, 2100, RED), "b" to Triple(1000, 2100, RED)), png = true) { src ->
        withView(docOf(ImageRef("#a", ""), ImageRef("#b", "")), images = src) { pv, bp ->
            val p1 = main { pv.page }!!
            val p2 = main { bp.next(p1) }!!
            val cl = main { pv.chapterLayout }!!
            val b1 = cl.image(0)!!; val b2 = cl.image(1)!!
            assertEquals(0, p1.span.lastPara); assertEquals(1, p2.span.firstPara)
            fun await(b: ImageBox) {
                val end = System.currentTimeMillis() + 5000
                while (bp.bitmaps.get(b) == null && System.currentTimeMillis() < end) { draw(pv); Thread.sleep(20) }
                assertNotNull("не загрузилась $b", bp.bitmaps.get(b))
            }
            await(b1)
            main { pv.prepare(p2) }
            await(b2)
            repeat(50) { draw(pv); Thread.sleep(20) }
            assertNotNull("заготовка вытеснила текущую", bp.bitmaps.get(b1))
            assertEquals(2, bp.decodes.get())
            Log.i("PageViewPerf", "PNG во весь экран: кэш ${bp.bitmaps.maxSize() / 1024} КБ, занято ${bp.bitmaps.size() / 1024} КБ, " +
                "бокс ${b1.w}x${b1.h}, bitmap ${bp.bitmaps.get(b1)!!.width}x${bp.bitmaps.get(b1)!!.height}")
        }
    }

    @Test fun imageLoadDoesNotBlockUi() = withImages(mapOf("a" to Triple(1600, 1200, RED), "b" to Triple(800, 600, RED))) { src ->
        withView(docOf("Текст.", ImageRef("#a", ""), "Текст.", ImageRef("#b", "")), images = src) { pv, bp ->
            val end = System.currentTimeMillis() + 5000
            while (bp.decodes.get() < 2 && System.currentTimeMillis() < end) { draw(pv); Thread.sleep(20) }
            assertEquals(2, bp.decodes.get())
            assertEquals("decode на главном потоке", 0, bp.decodesOnMain.get())
        }
    }

    /** Замер: листание книги с картинкой через страницу-две (синтетика, шум JPEG 800x1100), память процесса. */
    @Test fun perfFlipWithImages() = perfFlip(png = false)

    /** То же с PNG во весь экран (1080x2200, градиент с полосами): ARGB, ужимается под бюджет страницы. */
    @Test fun perfFlipWithPngImages() = perfFlip(png = true)

    private fun perfFlip(png: Boolean) {
        val (iw, ih) = if (png) 1080 to 2200 else 800 to 1100
        val img = android.graphics.Bitmap.createBitmap(iw, ih, android.graphics.Bitmap.Config.ARGB_8888)
        val rnd = java.util.Random(3)
        img.setPixels(IntArray(iw * ih) { i -> if (png) (0xFF shl 24) or ((i % iw * 255 / iw) shl 16) or (((i / iw) % 64 * 4) shl 8) else rnd.nextInt() or (0xFF shl 24) }, 0, iw, 0, 0, iw, ih)
        val bytes = java.io.ByteArrayOutputStream().also { img.compress(if (png) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        img.recycle()
        val enc = android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT)
        val sb = StringBuilder("<FictionBook><description><title-info><lang>ru</lang></title-info></description><body>")
        var n = 0
        repeat(4) { c ->
            sb.append("<section><title><p>Глава ${c + 1}</p></title>")
            repeat(30) { i -> sb.append("<p>").append(List(3) { long }.joinToString(" ")).append("</p>"); if (i % 4 == 3) sb.append("<image l:href=\"#i${n++}\"/>") }
            sb.append("</section>")
        }
        sb.append("</body>")
        repeat(n) { sb.append("<binary id=\"i$it\" content-type=\"image/jpeg\">$enc</binary>") }
        val f = File.createTempFile("perfimg", ".fb2", ctx.cacheDir).also { it.writeText(sb.append("</FictionBook>").toString()) }
        try {
            val doc = BookParser.parse(f.readBytes(), f.name)
            assertEquals(n, doc.images.size)
            BookImageSource(f).use { src ->
                System.gc(); Thread.sleep(300)
                val native0 = android.os.Debug.getNativeHeapAllocatedSize() / 1024 / 1024; val pss0 = android.os.Debug.getPss() / 1024
                withView(doc, images = src) { pv, bp ->
                    val flips = ArrayList<Long>(); var placeholders = 0
                    main {
                        pv.onZone = { z ->
                            if (z == Zone.NEXT) bp.next(pv.page!!)?.let { pv.page = it }
                            android.os.Looper.myQueue().addIdleHandler { pv.page?.let { bp.next(it) }?.let { pv.prepare(it) }; false }
                        }
                        pv.page?.let { bp.next(it) }?.let { pv.prepare(it) }
                    }
                    Thread.sleep(1500)
                    repeat(40) {
                        val drawn = CountDownLatch(1); var t0 = 0L
                        val ph = main { pv.placeholdersDrawn }
                        main { pv.onDrawn = { if (drawn.count > 0) { flips += (System.nanoTime() - t0) / 1_000_000; drawn.countDown() } } }
                        ins.runOnMainSync {
                            t0 = System.nanoTime()
                            val t = SystemClock.uptimeMillis(); val x = pv.width * 0.9f; val y = pv.height / 2f
                            MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0).also { pv.dispatchTouchEvent(it); it.recycle() }
                            MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0).also { pv.dispatchTouchEvent(it); it.recycle() }
                        }
                        assertTrue("перелистывание $it не нарисовано", drawn.await(5, TimeUnit.SECONDS))
                        main { pv.onDrawn = null }
                        if (main { pv.placeholdersDrawn } > ph) placeholders++
                        Thread.sleep(400)
                    }
                    val native1 = android.os.Debug.getNativeHeapAllocatedSize() / 1024 / 1024; val pss1 = android.os.Debug.getPss() / 1024
                    val s = flips.sorted()
                    val msg = "${if (png) "PNG" else "JPEG"} ${iw}x$ih ${bytes.size / 1024} КБ, картинок $n, листание с заготовкой: median=${s[s.size / 2]} p90=${s[s.size * 9 / 10]} max=${s.last()} | " +
                        "заглушка при первом кадре $placeholders из ${flips.size} | кэш ${bp.bitmaps.size() / 1024} из ${bp.bitmaps.maxSize() / 1024} КБ, decode ${bp.decodes.get()} | " +
                        "native $native0 -> $native1 МБ, pss $pss0 -> $pss1 МБ | $flips"
                    Log.i("PageViewPerf", msg)
                    // один кадр из сорока у телефона сбивает сама система (на A32 бывало 51 и 60 мс при p90 18-22), второй такой - уже наш
                    assertTrue(msg, s[s.size - 2] <= 50 && s.last() <= 100)
                }
            }
        } finally { f.delete() }
    }

    /** Замер Step 6 на настоящей книге: открытие из кэша до конца первой отрисовки, перелистывание касанием. */
    @Test fun perfOpenAndFlip() {
        val f = File(ctx.filesDir, "books-test/889671.fb2")
        assumeTrue("нет ${f.path}", f.exists())
        val cf = BookCache.file(File(ctx.cacheDir, "books"), f.path, "${f.length()}-${f.lastModified()}")
        if (BookCache.read(cf) == null) BookCache.write(BookParser.parse(f.readBytes(), f.name), cf)
        ActivityScenario.launch(TestHostActivity::class.java).use { sc ->
            val pv = place(sc)
            while (main { pv.width } == 0) Thread.sleep(20)
            val w = main { pv.textWidth }; val h = main { pv.textHeight }

            fun open(at: (BookDoc) -> Int): Pair<Long, BookPages> {
                val drawn = CountDownLatch(1)
                main { pv.page = null; pv.onDrawn = null }
                val t0 = System.nanoTime()
                val doc = BookCache.read(cf)!!
                val off = at(doc)
                lateinit var bp: BookPages
                var shown = false  // onReady закрытой книги может прийти позже close: свой флаг, не pv.page == null
                val show = { if (!shown) bp.pageAt(off)?.let { shown = true; pv.onDrawn = { drawn.countDown() }; pv.book = bp; pv.page = it } }
                main { bp = BookPages(doc, w, h, prefs, TextPaint(TextPaint.ANTI_ALIAS_FLAG), { show() }); show() }
                if (!drawn.await(20, TimeUnit.SECONDS)) {
                    val pm = ctx.getSystemService(android.os.PowerManager::class.java)
                    fail("первая страница не нарисована: page=${main { pv.page }} pageAt=${main { bp.pageAt(off) }} " +
                        "shown=${main { pv.isShown }} interactive=${pm.isInteractive} laid=${bp.laidOutChapters.size}")
                }
                return (System.nanoTime() - t0) / 1_000_000 to bp
            }

            val (open0, bp0) = open { 0 }
            bp0.close()
            val (openMid, bp) = open { it.length / 2 }
            Log.i("PageViewPerf", "open0=${open0}ms openMid=${openMid}ms")
            /** n касаний правой трети: (от DOWN до конца onDraw, сам onDraw). [prepare] - как хозяин: после
             *  перелистывания в простое UI-потока заготовить следующую страницу. */
            fun flips(n: Int, prepare: Boolean): Pair<List<Long>, List<Long>> {
                val total = ArrayList<Long>(); val draws = ArrayList<Long>()
                var zones = 0; var nulls = 0
                main {
                    pv.onZone = { z ->
                        zones++
                        if (z == Zone.NEXT) bp.next(pv.page!!)?.let { pv.page = it } ?: nulls++
                        if (prepare) android.os.Looper.myQueue().addIdleHandler { pv.page?.let { bp.next(it) }?.let { pv.prepare(it) }; false }
                    }
                    pv.page?.let { bp.next(it) }?.let { if (prepare) pv.prepare(it) }
                }
                repeat(n) {
                    val drawn = CountDownLatch(1)
                    var t0 = 0L
                    main {
                        pv.onDrawn = { total += (System.nanoTime() - t0) / 1_000_000; draws += pv.drawNs / 1_000_000; drawn.countDown() }
                    }
                    ins.runOnMainSync {
                        t0 = System.nanoTime()
                        val t = SystemClock.uptimeMillis()
                        val x = pv.width * 0.9f; val y = pv.height / 2f
                        MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0).also { pv.dispatchTouchEvent(it); it.recycle() }
                        MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0).also { pv.dispatchTouchEvent(it); it.recycle() }
                    }
                    if (!drawn.await(5, TimeUnit.SECONDS)) {
                        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
                        fail("перелистывание $it не нарисовано: zones=$zones nulls=$nulls page=${main { pv.page }} " +
                            "shown=${main { pv.isShown }} interactive=${pm.isInteractive} flips=$total")
                    }
                    main { pv.onDrawn = null }
                    Thread.sleep(150)
                }
                return total to draws
            }
            fun stat(l: List<Long>) = l.sorted().let { "median=${it[it.size / 2]} p90=${it[it.size * 9 / 10]} max=${it.last()}" }

            Thread.sleep(3000)  // соседние главы готовятся в фоне, остальная книга еще верстается
            val (busy, busyDraw) = flips(30, prepare = true)
            val end = System.currentTimeMillis() + 120_000
            while (bp.estimated() && System.currentTimeMillis() < end) Thread.sleep(200)
            val laid = !bp.estimated()
            Thread.sleep(500)
            val (raw, rawDraw) = flips(30, prepare = false)
            val (prep, prepDraw) = flips(30, prepare = true)

            // смена подсвеченного слова на той же странице: от highlight до конца onDraw
            val p = main { pv.page }!!
            val ws = main { pv.chapterLayout }!!.paras.filter { it.start < p.endOffset && it.start + it.text.length > p.startOffset }
                .flatMap { para -> Regex("\\p{L}+").findAll(para.text).map { para.start + it.range.first..para.start + it.range.last }.toList() }
                .filter { it.first >= p.startOffset && it.last < p.endOffset }.take(30)
            assertTrue("на странице нет слов", ws.size >= 10)
            val hl = ArrayList<Long>(); val hlDraw = ArrayList<Long>()
            for (w in ws) {
                val drawn = CountDownLatch(1)
                var t0 = 0L
                main {
                    pv.onDrawn = { hl += (System.nanoTime() - t0) / 1_000_000; hlDraw += pv.drawNs / 1_000_000; drawn.countDown() }
                    t0 = System.nanoTime(); pv.highlight(p.startOffset until p.endOffset, w)
                }
                assertTrue(drawn.await(5, TimeUnit.SECONDS))
                main { pv.onDrawn = null }
                Thread.sleep(50)
            }
            bp.close()
            val msg = "open0=${open0}ms openMid=${openMid}ms | заготовка, фон верстает: ${stat(busy)} onDraw ${stat(busyDraw)} | " +
                "книга сверстана=$laid, без заготовки: ${stat(raw)} onDraw ${stat(rawDraw)} | с заготовкой: ${stat(prep)} onDraw ${stat(prepDraw)} | " +
                "смена слова (${ws.size}): ${stat(hl)} onDraw ${stat(hlDraw)} | syncBuilds=${bp.syncBuilds.get()} raw=$raw prep=$prep busy=$busy"
            Log.i("PageViewPerf", msg)
            assertTrue(msg, open0 <= 1500 && openMid <= 1500)
            assertTrue(msg, (busy + prep).max() <= 50)
        }
    }

    // --- сноски внизу страницы ---

    private val words get() = long
    private val tale = "Объяснение старинного слова, которого в нынешних словарях уже не найти, с примерами из писем."
    /** Проза, стихи, эпиграф и подпись с метками; у третьей сноски [long] текста на полторы страницы. */
    private fun noted(long: Boolean = true): BookDoc {
        val kinds = listOf(ParaKind.EPIGRAPH, ParaKind.AUTHOR, ParaKind.TEXT, ParaKind.POEM, ParaKind.TEXT, ParaKind.TEXT, ParaKind.TEXT, ParaKind.TEXT)
        val ps = kinds.mapIndexed { i, k -> k to if (k == ParaKind.AUTHOR) "Старый поэт[$i]" else "Раз слово[$i] и дальше. $words" }.toTypedArray()
        val doc = book(*ps, notes = ps.indices.associateWith { i -> listOf(NoteRef(ps[i].second.indexOf("[$i]") + 3, "n$i", "[$i]")) })
        return doc.copy(notes = ps.indices.associate { i -> "n$i" to listOf(Para(ParaKind.TEXT, if (long && i == 2) List(40) { tale }.joinToString(" ") else tale, emptyList(), emptyList(), 0)) })
    }

    /** Все страницы книги по очереди на экране. */
    private fun eachPage(pv: PageView, bp: BookPages, test: (Page) -> Unit) {
        var at = 0
        while (at < bp.length) { val p = awaitPage(bp, at); assertEquals(at, p.startOffset); main { pv.page = p }; test(p); at = p.endOffset }
    }

    @Test fun pageNotesUnderText14() = notesUnderText(14f)
    @Test fun pageNotesUnderText40() = notesUnderText(40f)
    private fun notesUnderText(size: Float) {
        prefs.pageNotes = true; prefs.fontSizeSp = size
        val doc = noted(); val paras = doc.chapters[0].paras; val seen = ArrayList<String>()
        withView(doc) { pv, bp -> eachPage(pv, bp) { p ->
            val here = paras.filter { it.start + it.notes[0].at - 3 in p.startOffset until p.endOffset }.map { it.notes[0].id }
            val feet = main { pv.feet }
            assertEquals("$p", here, feet.map { it.ref.id }); seen += here
            if (feet.isEmpty()) return@eachPage
            val ids = main { pv.nodeIds }
            val text = ids.indices.filter { ids[it] % 2 == 0 }.maxOf { bounds(pv, it).bottom }
            val notes = ids.indices.toList().takeLast(feet.size).map { bounds(pv, it) }
            assertTrue("сноски на тексте: $text и $notes", text < notes[0].top)
            assertTrue("за нижним полем", notes.last().bottom <= pv.height - pv.textBottom + 2)
            assertTrue("больше трети: $notes", feet.size > 1 || notes.last().bottom - notes[0].top <= pv.textHeight / 3)
            val b = draw(pv); val bg = b.getPixel(1, 1)
            fun ink(y0: Int, y1: Int) = (y0 until y1).sumOf { y -> (pv.textLeft until pv.width - pv.textRight step 2).count { b.getPixel(it, y) != bg } }
            for (r in notes) assertTrue("пусто на месте сноски $r", ink(r.top, r.bottom) > 50)
            val rule = notes[0].top - main { pv.chapterLayout!!.ruleUp }
            val line = (rule - 4..rule + 1).maxOf { ink(it, it + 1) } * 2
            assertEquals("черта в треть ширины", pv.textWidth / 3f, line.toFloat(), 4f)
        } }
        assertEquals(paras.indices.map { "n$it" }, seen)
    }

    /** Метки вплотную: касание середины каждой открывает ее, хотя места касания у них общие. Одна сноска под двумя номерами стоит внизу с каждым. */
    @Test fun closeMarksAndTwoNumbers() {
        prefs.pageNotes = true; prefs.fontSizeSp = 14f
        val text = "Вспомнил[1][2] и пошел[7] дальше."
        fun ref(l: String, id: String) = NoteRef(text.indexOf(l) + 3, id, l)
        val doc = book(ParaKind.TEXT to text, notes = mapOf(0 to listOf(ref("[1]", "n1"), ref("[2]", "n2"), ref("[7]", "n1"))))
        withView(doc.copy(notes = listOf("n1", "n2").associateWith { listOf(Para(ParaKind.TEXT, tale, emptyList(), emptyList(), 0)) })) { pv, _ ->
            assertEquals(listOf("[1]", "[2]", "[7]"), main { pv.feet }.map { it.ref.label })
            assertEquals(listOf("[1]", "[2]", "[7]"), main { pv.feet }.map { it.layout.text.toString().take(3) })
            val got = ArrayList<String>(); main { pv.onNote = { got += it } }
            for (i in 1..3) bounds(pv, i).let { tap(pv, it.exactCenterX(), it.exactCenterY()) }
            assertEquals(listOf("n1", "n2", "n1"), got)
        }
    }

    @Test fun pageNoteOpensByTouchAndReader() {
        prefs.pageNotes = true
        withView(noted()) { pv, _ ->
            val got = ArrayList<String>(); val zones = ArrayList<Zone>()
            main { pv.onNote = { got += it }; pv.onZone = { zones += it } }
            val feet = main { pv.feet }; val n = node(pv, AccessibilityNodeProvider.HOST_VIEW_ID).childCount
            assertTrue(feet.size >= 3); assertEquals(n, main { pv.nodeIds }.toSet().size)
            for ((k, f) in feet.withIndex()) {
                val i = n - feet.size + k; val r = bounds(pv, i)
                // узел читает сноску целиком, даже если внизу она с многоточием
                assertEquals(ctx.getString(R.string.reader_note_text, ctx.getString(R.string.reader_note, "$k"), if (k == 2) List(40) { tale }.joinToString(" ") else tale), node(pv, i).contentDescription.toString())
                got.clear(); tap(pv, r.left + 5f, r.exactCenterY()); assertEquals(listOf(f.ref.id), got)
                got.clear(); main { provider(pv).performAction(pv.nodeIds[i], AccessibilityNodeInfo.ACTION_CLICK, null) }; assertEquals(listOf(f.ref.id), got)
            }
            assertTrue(zones.isEmpty()); assertTrue(main { feet[2].layout.run { getEllipsisCount(lineCount - 1) } } > 0)
        }
    }

    /** Голос читает сноску: она подсвечена вместе с предложением, страница та же. */
    @Test fun spokenPageNoteLit() {
        prefs.pageNotes = true
        val doc = noted()
        withView(doc) { pv, _ ->
            val p = doc.chapters[0].paras[0]; val was = main { pv.page }
            fun lit() = main { android.graphics.RectF().also { pv.sentencePath.computeBounds(it, true) }.bottom }
            main { pv.highlight(p.start..p.start + 5, null) }
            val foot = pv.height - pv.textBottom + main { pv.feet[0].top }
            assertTrue(lit() < foot)
            main { pv.highlight(p.start..p.start + 5, null, p.start + p.notes[0].at) }
            assertTrue(lit() > foot); assertEquals(was, main { pv.page })
            main { pv.highlight(p.start..p.start + 5, null) }; assertTrue(lit() < foot)
        }
    }
}
