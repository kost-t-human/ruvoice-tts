package ru.kost.ruvoice.reader

import android.content.Context
import android.content.SharedPreferences
import android.text.TextPaint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.restorePrefs
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class ChapterLayoutDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val sp: SharedPreferences = ctx.getSharedPreferences("reading", Context.MODE_PRIVATE)
    private lateinit var saved: Map<String, *>
    private lateinit var prefs: ReadingPrefs

    @Before fun save() { saved = HashMap(sp.all); sp.edit().clear().commit(); prefs = ReadingPrefs(ctx) }
    @After fun restore() { restorePrefs(sp, saved) }

    private val words = "Подпоручик Ржевский неторопливо рассматривал достопримечательности провинциального города и размышлял о превратностях судьбы".split(" ")

    private fun book(chapters: Int, parasPer: Int, kinds: (Int) -> ParaKind = { ParaKind.TEXT }): BookDoc {
        var off = 0
        val chs = List(chapters) { c ->
            Chapter("Глава $c", List(parasPer) { i ->
                val text = if (i % 7 == 6) "" else List(30 + i) { words[(it + i + c) % words.size] }.joinToString(" ")
                val k = kinds(i)
                val t = if (k == ParaKind.IMAGE) "" else text
                Para(k, t, emptyList(), emptyList(), off).also { off += t.length + 1 }
            })
        }
        return BookDoc("t", "a", "ru", chs, emptyMap(), null)
    }

    private fun pages(doc: BookDoc, onReady: () -> Unit = {}) = BookPages(doc, 600, 900, prefs, TextPaint(), onReady)

    private fun awaitPage(bp: BookPages, off: Int): Page {
        val end = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < end) { bp.pageAt(off)?.let { return it }; Thread.sleep(20) }
        fail("страница $off не сверстана"); throw IllegalStateException()
    }

    /** Оболочка подменила шрифты одним своим: "С засечками" и "Моно" берутся из приложения, начертания разные. */
    @Test fun ownFontsInsteadOfSwapped() {
        fun w(t: android.graphics.Typeface, s: Int = 0) = TextPaint().apply { textSize = 100f; typeface = android.graphics.Typeface.create(t, s) }.measureText("Жизнь moim 12")
        SystemType.oneFont = true
        try {
            val own = listOf("serif", "sans", "mono").map { prefs.typeface = it; prefs.resolveTypeface() }
            assertEquals("три разных", 3, own.map { w(it) }.toSet().size); assertNotEquals(android.graphics.Typeface.SERIF, own[0]); assertEquals(android.graphics.Typeface.SANS_SERIF, own[1])
            assertEquals("начертания", 4, (0..3).map { w(own[0], it) }.toSet().size)
        } finally { SystemType.oneFont = null }
        prefs.typeface = "serif"; assertEquals("здесь система рисует сама", android.graphics.Typeface.SERIF, prefs.resolveTypeface()); assertTrue(SystemType.justifies || android.os.Build.VERSION.SDK_INT < 26)
    }

    /** Просвет после названия главы: только он и растет, у названия в две строки - после второй; исходное ничего не двигает. */
    @Test fun gapAfterChapterName() {
        val kinds = listOf(ParaKind.TITLE, ParaKind.SUBTITLE, ParaKind.TEXT, ParaKind.TEXT, ParaKind.SUBTITLE, ParaKind.TEXT)
        assertArrayEquals(booleanArrayOf(false, false, true, false, false, false), ChapterLayout.afterHead(book(1, 6) { kinds[it] }.chapters[0].paras))
        val doc = book(1, 6) { kinds[it] }; fun layout() = ChapterLayout(0, doc, 600, TextPaint(), prefs)
        val was = layout(); prefs.headGapEm = 2f; val now = layout(); val em = now.gaps[2] - was.gaps[2]
        assertTrue("$em", em > 0); assertEquals(was.gaps.toList().mapIndexed { i, g -> if (i == 2) g + em else g }, now.gaps.toList())
        assertEquals("свиток", was.tops[1], now.tops[1]); assertEquals(was.tops[2] + em, now.tops[2]); assertEquals(was.height + em, now.height)
    }

    /** Система строк не растягивает: растягиваем сами. Буквы стоят там же, где у системы, край ровный, касание и подсветка - по рисунку. */
    @Test fun ownStretch() {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 26); prefs.justify = true; prefs.hyphenation = Hyphenation.NORMAL
        val text = (words + words + words).joinToString(" "); val styles = listOf(StyleSpan(12, 60, Style.ITALIC), StyleSpan(80, 120, Style.BOLD))
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, text, styles, emptyList(), 0)))), emptyMap(), null)
        fun layout(own: Boolean): ChapterLayout { SystemType.stretches = !own; return try { ChapterLayout(0, doc, 900, TextPaint().apply { color = -1 }, prefs) } finally { SystemType.stretches = null } }
        val sys = layout(false); val own = layout(true); val a = sys.layouts[0]; val b = own.layouts[0]
        assertTrue(b.lineCount > 3); var same = 0
        val q = android.graphics.Bitmap.createBitmap(900, b.height, android.graphics.Bitmap.Config.ARGB_8888).also { b.draw(android.graphics.Canvas(it)) }
        for (n in 0 until b.lineCount - 1) {
            val edge = (899 downTo 0).first { x -> (b.getLineTop(n) until b.getLineBottom(n)).any { q.getPixel(x, it) != 0 } }
            // строка из одного слова не тянется и у системы
            if (b.text.subSequence(b.getLineStart(n), b.getLineVisibleEnd(n)).trim().contains(' ')) assertTrue("край строки $n: $edge", edge >= 890)
            // строки система бьет чуть иначе, когда растягивает сама: сверяем те, что совпали
            val twin = a.getLineStart(n) == b.getLineStart(n) && a.getLineEnd(n) == b.getLineEnd(n); if (twin) same++
            for (i in b.getLineStart(n) until b.getLineVisibleEnd(n)) {
                val x = own.x(0, n, i); if (twin) assertEquals("буква $i", sys.x(0, n, i), x, 1.5f)
                assertTrue("касание $i -> ${own.offsetAt(0, n, x + 0.5f)}", own.offsetAt(0, n, x + 0.5f) in i - 1..i + 1)
            }
        }
        assertTrue("совпавших строк нет", same > 0); q.recycle()
    }

    /** Свое растягивание не дороже системного больше чем втрое: верстка идет в фоне, и нужно оно немногим телефонам. */
    @Test fun ownStretchIsCheap() {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 26); prefs.justify = true; val doc = book(1, 60)
        val b = android.graphics.Bitmap.createBitmap(900, 1600, android.graphics.Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(b)
        fun spent(own: Boolean): Long { SystemType.stretches = !own; try { return List(5) { val t = System.nanoTime(); val l = ChapterLayout(0, doc, 900, TextPaint(), prefs); for (x in l.layouts.take(8)) x.draw(c); System.nanoTime() - t }.sorted()[2] / 1000 } finally { SystemType.stretches = null } }
        spent(false); val sys = spent(false); val own = spent(true); android.util.Log.i("RuVoiceTest", "выключка: система $sys мкс, своя $own мкс"); assertTrue("$sys и $own", own < sys * 3); b.recycle()
    }

    @Test fun hyphenationWorks() {
        assumeTrue(Hyphens.rules("ru") != null)
        prefs.hyphenation = Hyphenation.NORMAL; prefs.justify = false
        val long = List(40) { "достопримечательностями" }.joinToString(" ")
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, long, emptyList(), emptyList(), 0)))), emptyMap(), null)
        val l = ChapterLayout(0, doc, 200, TextPaint(), prefs).layouts[0]
        val inWord = (0 until l.lineCount - 1).any { val e = l.getLineEnd(it); long[e - 1] != ' ' && long[e] != ' ' }
        assertTrue("нет строки, оборванной внутри слова", inWord)
    }

    @Test fun pagesCoverChapter() {
        val doc = book(1, 50)
        val cl = ChapterLayout(0, doc, 600, TextPaint(), prefs)
        val pg = cl.pages(900)
        assertTrue(pg.size > 1)
        assertEquals(doc.chapters[0].start, pg.first().startOffset)
        for (i in 1 until pg.size) assertEquals(pg[i - 1].endOffset, pg[i].startOffset)
        assertEquals(doc.length, pg.last().endOffset)
    }

    /** Лишний пробел места не занимает и ничем не рисуется: строка той же ширины и вида, что без него, любым шрифтом. */
    @Test fun tidySpacesTakeNoRoom() {
        prefs.justify = false; prefs.redLineEm = 0f
        fun line(s: String) = ChapterLayout(0, BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, s, emptyList(), emptyList(), 0)))), emptyMap(), null), 900, TextPaint(), prefs).layouts[0]
        fun pixels(l: android.text.Layout): List<Int> {
            val b = android.graphics.Bitmap.createBitmap(l.width, l.height, android.graphics.Bitmap.Config.ARGB_8888); l.draw(android.graphics.Canvas(b))
            return IntArray(l.width * l.height).also { b.getPixels(it, 0, l.width, 0, 0, l.width, l.height) }.toList()
        }
        val loose = "« Кот » , он"; val clean = "«Кот», он"
        for (f in listOf("serif", "sans", "mono")) {
            prefs.typeface = f
            prefs.tidySpaces = false; val raw = line(loose); val want = line(clean); assertTrue(f, raw.getLineWidth(0) > want.getLineWidth(0) + 1)
            prefs.tidySpaces = true; val got = line(loose)
            assertEquals(f, want.getLineWidth(0), got.getLineWidth(0), 0.5f); assertEquals(f, loose.length, got.text.length); assertTrue(f, pixels(want) == pixels(got))
        }
    }

    /** Название под номером и там, где влезло бы в строку; знаков в верстке столько же, в тексте абзаца ничего не рвется. */
    @Test fun chapterNameOnItsLine() {
        fun lines(k: ParaKind, s: String) = ChapterLayout(0, BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(k, s, emptyList(), emptyList(), 0)))), emptyMap(), null), 5000, TextPaint(), prefs).layouts[0]
            .let { l -> assertEquals(s.length, l.text.length); (0 until l.lineCount).map { s.substring(l.getLineStart(it), l.getLineEnd(it)).trim() } }
        val s = "Глава 4. Хозяйка острова"
        assertEquals(listOf("Глава 4.", "Хозяйка острова"), lines(ParaKind.TITLE, s)); assertEquals(listOf(s), lines(ParaKind.TEXT, s)); assertEquals(listOf("Глава 4"), lines(ParaKind.TITLE, "Глава 4"))
        prefs.headBreak = false; assertEquals(listOf(s), lines(ParaKind.TITLE, s))
    }

    @Test fun imageParagraphKeepsModelOffsets() {
        val doc = book(1, 12) { if (it == 3) ParaKind.IMAGE else ParaKind.TEXT }
        val pg = ChapterLayout(0, doc, 600, TextPaint(), prefs).pages(300)
        for (i in 1 until pg.size) assertEquals(pg[i - 1].endOffset, pg[i].startOffset)
        assertEquals(doc.length, pg.last().endOffset)
    }

    /** Размер заголовков: строка выше или ниже обычной, "как текст" - ровно с абзацем; буквы заголовка внизу не обрезаны; место то же. */
    @Test fun headingsScaleAndKeepPlace() {
        val doc = book(1, 40) { if (it % 5 == 0) ParaKind.TITLE else ParaKind.TEXT }
        val h = Headings.entries.associateWith { v -> prefs.headings = v; ChapterLayout(0, doc, 600, TextPaint(), prefs).run {
            for (l in 0 until layouts[0].lineCount) assertTrue("$v", inkBottom(0, l) >= layouts[0].getLineBaseline(l) + layouts[0].paint.fontMetrics.descent * v.title - 1)
            layouts[0].let { it.getLineDescent(0) - it.getLineAscent(0) } to layouts[1].let { it.getLineDescent(0) - it.getLineAscent(0) }
        } }
        assertTrue("$h", h.getValue(Headings.LARGER).first > h.getValue(Headings.NORMAL).first && h.getValue(Headings.NORMAL).first > h.getValue(Headings.TEXT).first)
        h.getValue(Headings.TEXT).let { (title, text) -> assertEquals(text.toFloat(), title.toFloat(), 1f) }
        prefs.headings = Headings.NORMAL
        val bp = pages(doc); val x = doc.chapters[0].paras[31].start + 20
        awaitPage(bp, x)
        for (v in listOf(Headings.LARGER, Headings.TEXT)) { prefs.headings = v; bp.relayout(600, 900); awaitPage(bp, x).let { assertTrue("$v", x in it.startOffset until it.endOffset) } }
    }

    @Test fun sameOffsetAfterRelayout() {
        prefs.fontSizeSp = 20f
        val doc = book(3, 40)
        val bp = pages(doc)
        val x = doc.chapters[1].paras[20].start + 50
        val p0 = awaitPage(bp, x)
        assertTrue(x in p0.startOffset until p0.endOffset)
        prefs.fontSizeSp = 26f
        bp.relayout(600, 900)
        val p1 = awaitPage(bp, x)
        assertTrue(x in p1.startOffset until p1.endOffset)
    }

    /** Поворот туда и обратно 10 раз: страница ищется по якорю, якорь не меняется, страница не уезжает. После relayout
     *  первой верстается глава якоря, даже если фокус ушел в соседнюю (заготовка следующей страницы). */
    @Test fun rotateBackAndForthKeepsPage() {
        val doc = book(3, 40)
        val bp = pages(doc)
        val x = doc.chapters[1].paras[30].start + 20
        bp.anchor = x
        val p0 = awaitPage(bp, bp.anchor)
        val end = System.currentTimeMillis() + 15000
        while (bp.laidOutChapters.size < 3 && System.currentTimeMillis() < end) Thread.sleep(20)
        repeat(10) { i ->
            for ((w, h) in listOf(900 to 600, 600 to 900)) {
                var last = bp.pageAt(bp.anchor)!!
                while (true) last = bp.next(last)?.takeIf { it.chapter == 1 } ?: break
                bp.next(last)  // заготовка первой страницы главы 2: фокус уходит туда
                bp.relayout(w, h)
                var first = emptySet<Int>()
                val e2 = System.currentTimeMillis() + 15000
                while (first.isEmpty() && System.currentTimeMillis() < e2) { first = bp.laidOutChapters; Thread.sleep(2) }
                assertTrue("круг $i ${w}x$h: первой сверстана $first, а не глава якоря", 1 in first)
                val p = awaitPage(bp, bp.anchor)
                assertEquals(x, bp.anchor)
                assertTrue("круг $i ${w}x$h: $p без якоря", x in p.startOffset until p.endOffset)
                if (h == 900) assertEquals(p0, p)
            }
        }
        bp.close()
    }

    /** Размеры 12-64 sp, интервалы 0.9-2.0, поля (размер страницы): низ глифов последней строки страницы в пределах
     *  высоты, заголовок не последней строкой страницы. */
    @Test fun noLineCutAtEdge() {
        var off = 0
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", List(40) { i ->
            val k = if (i % 9 == 4) ParaKind.TITLE else ParaKind.TEXT
            val t = if (k == ParaKind.TITLE) "Глава $i" else if (i % 7 == 6) "" else List(30 + i) { words[(it + i) % words.size] }.joinToString(" ")
            Para(k, t, emptyList(), emptyList(), off).also { off += t.length + 1 }
        })), emptyMap(), null)
        val kinds = doc.chapters[0].paras.map { it.kind }
        var checked = 0; var titleAtBottom = 0
        val cut = ArrayList<String>()
        for (sz in listOf(12f, 20f, 28f, 40f, 52f, 64f)) for (ls in listOf(0.9f, 1.0f, 1.15f, 1.5f, 2.0f)) {
            prefs.fontSizeSp = sz; prefs.lineSpacing = ls
            for ((w, h) in listOf(600 to 900, 560 to 857, 480 to 731)) {
                val cl = ChapterLayout(0, doc, w, TextPaint(), prefs)
                val pg = cl.pages(h)
                for ((pi, p) in pg.withIndex()) {
                    val s = p.span
                    var y = 0; var origin = 0; var started = false
                    for (i in s.firstPara..s.lastPara) {
                        val l = cl.layouts[i]
                        val l0 = if (i == s.firstPara) s.firstLine else 0
                        val l1 = if (i == s.lastPara) s.endLine else l.lineCount
                        if (l1 <= l0) continue
                        if (started && l0 == 0) y += cl.gaps[i]
                        origin = y - l.getLineTop(l0); y = origin + l.getLineBottom(l1 - 1); started = true
                    }
                    val l = cl.layouts[s.lastPara]
                    // заголовок вместе с первой строкой следующего абзаца выше страницы: держать нечем, режется как влезло
                    if (pi < pg.size - 1 && kinds[s.lastPara] == ParaKind.TITLE &&
                        l.getLineBottom(l.lineCount - 1) + cl.gaps[s.lastPara + 1] + cl.layouts[s.lastPara + 1].getLineBottom(0) <= h) titleAtBottom++
                    if (kinds[s.lastPara] != ParaKind.TEXT) continue
                    val ink = origin + l.getLineBaseline(s.endLine - 1) + l.paint.fontMetricsInt.descent
                    checked++
                    if (ink > h) cut += "${sz}sp x$ls ${w}x$h стр.$pi: низ $ink > $h"
                }
            }
        }
        assertTrue(checked > 100)
        assertTrue("обрезано ${cut.size}: ${cut.take(5)}", cut.isEmpty())
        assertEquals("заголовок последней строкой страницы", 0, titleAtBottom)
    }

    /** Фоновая верстка после relayout берет новый размер, а не размер конструктора. */
    @Test fun relayoutUsesNewSize() {
        val doc = book(1, 12)
        val bp = pages(doc)
        try {
            val big = awaitPage(bp, 0)
            bp.relayout(600, 300)
            val small = awaitPage(bp, 0)
            assertTrue("страница не стала короче: $big -> $small", small.endOffset < big.endOffset)
        } finally { bp.close() }
    }

    /** Жалоба "выбирай любую - будет как было": варианты переносов дают разную верстку, а замена правил рвет слова, как русские. */
    @Test fun hyphenationOptionsDiffer() {
        assumeTrue(Hyphens.rules("ru") != null)
        fun ends(h: Hyphenation, lang: String = "ru"): List<Int> {
            prefs.hyphenation = h; prefs.justify = true
            val l = ChapterLayout(0, book(1, 6).copy(lang = lang), 700, TextPaint(), prefs).layouts
            return l.flatMapIndexed { i, x -> (0 until x.lineCount).map { x.getLineEnd(it) + 10000 * i } }
        }
        fun broken(e: List<Int>) = e.count { val t = book(1, 6).chapters[0].paras[it / 10000].text; val o = it % 10000; o in 1 until t.length && t[o - 1] != ' ' && t[o] != ' ' }
        val none = ends(Hyphenation.NONE); val normal = ends(Hyphenation.NORMAL); val full = ends(Hyphenation.FULL); val near = ends(Hyphenation.FULL, "mn")
        android.util.Log.i("PROBE", "переносов: нет ${broken(none)}, обычные ${broken(normal)}, чаще ${broken(full)}, по чужим правилам ${broken(near)}; строк ${none.size} ${normal.size} ${full.size} ${near.size}")
        assertTrue(broken(none) < 3)   // слово длиннее строки рвется и без переносов
        assertTrue(broken(normal) > broken(none) + 5); assertTrue(broken(full) >= broken(normal)); assertTrue(broken(near) > broken(none) + 5)
    }

    @Test fun hyphenationNoneNoHyphens() {
        prefs.hyphenation = Hyphenation.NONE; prefs.justify = false
        val word = "достопримечательностями"
        val long = List(40) { word }.joinToString(" ")
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, long, emptyList(), emptyList(), 0)))), emptyMap(), null)
        val cl = ChapterLayout(0, doc, 1000, TextPaint(), prefs)
        val l = cl.layouts[0]
        assertTrue("слово не влезает в строку, перенос без дефиса был бы по буквам", l.paint.measureText(word) < 950)
        assertTrue(l.lineCount > 3)
        assertFalse("перенос внутри слова при NONE", (0 until l.lineCount - 1).any { val e = l.getLineEnd(it); long[e - 1] != ' ' && long[e] != ' ' })
    }

    @Test fun poemHangingIndentNoHyphens() {
        assumeTrue(Hyphens.rules("ru") != null)
        prefs.hyphenation = Hyphenation.NORMAL
        // ширина 1000: слово целиком влезает в строку даже у заголовка, иначе оно рвется по буквам без всяких переносов
        val long = List(8) { "неторопливо рассматривал достопримечательности" }.joinToString(" ")
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(
            Para(ParaKind.POEM, long, emptyList(), emptyList(), 0),
            Para(ParaKind.TITLE, long, emptyList(), emptyList(), long.length + 1),
            Para(ParaKind.SUBTITLE, long, emptyList(), emptyList(), 2 * long.length + 2)))), emptyMap(), null)
        val cl = ChapterLayout(0, doc, 1000, TextPaint(), prefs)
        for (l in cl.layouts) {
            assertTrue(l.lineCount > 2)
            assertFalse("перенос внутри слова", (0 until l.lineCount - 1).any { val e = l.getLineEnd(it); long[e - 1] != ' ' && long[e] != ' ' })
        }
        val poem = cl.layouts[0]
        val x0 = poem.getPrimaryHorizontal(poem.getLineStart(0)); val x1 = poem.getPrimaryHorizontal(poem.getLineStart(1))
        assertTrue("нет висячего отступа: $x0 / $x1", x1 > x0)
        assertEquals(x1, poem.getPrimaryHorizontal(poem.getLineStart(2)))
    }

    /** Самым крупным шрифтом стихи остаются на странице: отступ не больше четверти ее ширины, строки не за краем. */
    @Test fun hugePoemStaysOnPage() {
        prefs.fontSizeSp = 64f
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.POEM, "Мой дядя самых честных правил, когда не в шутку занемог", emptyList(), emptyList(), 0)))), emptyMap(), null)
        val l = ChapterLayout(0, doc, 600, TextPaint(), prefs).layouts[0]
        for (i in 0 until l.lineCount) { assertTrue("строка $i с ${l.getLineLeft(i)}", l.getPrimaryHorizontal(l.getLineStart(i)) <= 151); assertTrue("строка $i до ${l.getLineRight(i)}", l.getLineRight(i) <= 601) }
    }

    /** Вид сменили, а перевестки еще не было: верстка идет дальше, и страницы все прежнего вида, новый - после нее. И то же, когда настройку сменили
     * и вернули, пока глава собиралась: до сборки и после нее она прежняя. */
    @Test fun newLookWaitsForRelayout() {
        val doc = book(6, 12); prefs.lineSpacing = 1f
        fun all(bp: BookPages): List<Page> {
            awaitPage(bp, 0); val end = System.currentTimeMillis() + 15000
            while (bp.estimated()) { assertTrue("не сверстано", System.currentTimeMillis() < end); Thread.sleep(20) }
            return generateSequence(bp.pageAt(0)) { bp.next(it) }.toList()
        }
        val bp = pages(doc)
        val passing = object : SharedPreferences by sp {
            override fun getFloat(k: String, d: Float) = if (k == "lineSpacing" && Throwable().stackTrace.any { ".ChapterLayout" in it.className }) 2f else sp.getFloat(k, d)
        }
        val torn = BookPages(doc, 600, 900, ReadingPrefs(ctx, passing), TextPaint(), {})
        try {
            val was = all(bp); assertEquals("сменили и вернули", was, all(torn))
            bp.screenOn = false; bp.relayout(600, 900); prefs.fontSizeSp = 40f; bp.screenOn = true; assertEquals("сменили", was, all(bp))
            bp.relayout(600, 900); assertTrue(all(bp).size > was.size)
        } finally { bp.close(); torn.close() }
    }

    /** Замер: растягивает ли выравнивание по ширине неразрывный пробел. getPrimaryHorizontal выравнивания не видит,
     *  поэтому строки рисуются в картинку и меряются пустые столбцы между словами (px). */
    @Test fun nbspJustifyMeasure() {
        val raw = "Он шел в лес и к реке, а потом у дома с ним снова говорил о том, что я давно знал, — и это было " +
            "тяжело. Подпоручик Ржевский неторопливо рассматривал в окно достопримечательности и к вечеру устал, а утром " +
            "снова пошел в город и к знакомым — они жили у реки с детьми и собакой, а я с ними."
        val text = ParaStyles.nbsp(raw)
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = ParaStyles.emPx(ctx, prefs); typeface = android.graphics.Typeface.SERIF; textLocale = java.util.Locale("ru")
        }
        fun layout(justify: Boolean) = android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, 600)
            .setIncludePad(false).setBreakStrategy(android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setJustificationMode(if (justify) android.text.Layout.JUSTIFICATION_MODE_INTER_WORD else android.text.Layout.JUSTIFICATION_MODE_NONE)
            .build()
        val thr = (paint.measureText(" ") * 0.5f).toInt()
        /** Пустые промежутки строки слева направо, с типом разделителя: ' ' или nbsp. null - не совпало число. */
        fun gaps(l: android.text.StaticLayout, line: Int): List<Pair<Char, Int>>? {
            val top = l.getLineTop(line); val h = l.getLineBottom(line) - top
            val bmp = android.graphics.Bitmap.createBitmap(l.width, h, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp); c.translate(0f, -top.toFloat()); c.clipRect(0, top, l.width, top + h); l.draw(c)
            val px = IntArray(l.width * h); bmp.getPixels(px, 0, l.width, 0, 0, l.width, h)
            val ink = BooleanArray(l.width) { x -> (0 until h).any { y -> (px[y * l.width + x] ushr 24) > 40 } }
            val out = ArrayList<Int>(); var run = 0
            for (x in ink.indexOfFirst { it }..ink.indexOfLast { it }) if (!ink[x]) run++ else { if (run >= thr) out += run; run = 0 }
            val seps = (l.getLineStart(line) until l.getLineEnd(line)).map { text[it] }.dropLastWhile { it == ' ' }.filter { it == ' ' || it == '\u00A0' }
            return if (seps.size == out.size) seps.zip(out) else null
        }
        val j = layout(true); val n = layout(false)
        val natural = (0 until n.lineCount).mapNotNull { gaps(n, it) }.flatten()
        val natSp = natural.filter { it.first == ' ' }.map { it.second }; val natNb = natural.filter { it.first != ' ' }.map { it.second }
        val sb = StringBuilder("без выравнивания: пробел ${natSp.average()} nbsp ${natNb.average()} | по ширине: ")
        val ratios = ArrayList<Double>()
        for (line in 0 until j.lineCount - 1) {
            val g = gaps(j, line) ?: run { sb.append("стр$line не разобрана; "); null } ?: continue
            val sp = g.filter { it.first == ' ' }.map { it.second }; val nb = g.filter { it.first != ' ' }.map { it.second }
            if (nb.isNotEmpty() && sp.isNotEmpty()) ratios += nb.average() / sp.average()
            sb.append("стр$line пробелы $sp nbsp $nb; ")
        }
        val msg = "nbsp/пробел в строке ср ${ratios.average()} ($ratios) | $sb"
        android.util.Log.i("TypoMeasure", msg)
        assertTrue(msg, ratios.isNotEmpty())
    }

    /** В строку входит меньше 28 букв: по левому краю, пока не попросили и таких. */
    @Test fun shortLinesNotJustified() {
        prefs.justify = true
        val t = List(12) { "в аптеку, не в свою обычную, а в чужую" }.joinToString(" ")
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, t, emptyList(), emptyList(), 0)))), emptyMap(), null)
        fun mode(w: Int) = ChapterLayout(0, doc, w, TextPaint(), prefs).layouts[0].let { l -> (0 until l.lineCount - 1).map { l.getLineEnd(it) - l.getLineStart(it) }.average() to ('\u00A0' in l.text) }   // однобуквенные склеены, только когда по ширине не растягивают
        val em = ParaStyles.emPx(ctx, prefs)
        val (short, left) = mode((em * 10).toInt()); val (long, wide) = mode((em * 20).toInt())
        assertTrue("букв в строке $short и $long", short < 28 && long > 28)
        assertTrue("короткие строки по ширине", left); assertFalse("длинные не по ширине", wide)
        assertTrue(ChapterLayout.shortLines(prefs, (em * 10).toInt())); assertFalse(ChapterLayout.shortLines(prefs, (em * 20).toInt()))
        prefs.justifyShort = true
        try { assertFalse("попросили и короткие", mode((em * 10).toInt()).second) } finally { prefs.justifyShort = false }
    }

    @Test fun nbspInLayoutText() {
        prefs.justify = true
        val t = "Шел в лес — и к дому"
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(
            Para(ParaKind.TEXT, t, emptyList(), emptyList(), 0),
            Para(ParaKind.POEM, t, emptyList(), emptyList(), t.length + 1)))), emptyMap(), null)
        val cl = ChapterLayout(0, doc, 1000, TextPaint(), prefs)
        assertEquals("Шел в лес_— и к дому", cl.layouts[0].text.toString().replace('\u00A0', '_'))
        assertEquals("Шел в_лес_— и_к_дому", cl.layouts[1].text.toString().replace('\u00A0', '_'))
    }

    /** Замер: верстка главы ~60 000 символов при разных setBreakStrategy (медиана 5 прогонов, вперемешку). */
    @Test fun breakStrategyTiming() {
        val words = "Подпоручик Ржевский неторопливо рассматривал в окно достопримечательности провинциального города, и размышлял о превратностях судьбы, а потом — к вечеру — пошел домой".split(" ")
        var off = 0
        val paras = List(190) { i ->
            val t = List(30 + i % 25) { words[(it * 7 + i) % words.size] }.joinToString(" ")
            Para(ParaKind.TEXT, t, emptyList(), emptyList(), off).also { off += t.length + 1 }
        }
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", paras)), emptyMap(), null)
        assertTrue("${doc.length}", doc.length in 50_000..70_000)
        val names = mapOf(android.text.Layout.BREAK_STRATEGY_SIMPLE to "SIMPLE", android.text.Layout.BREAK_STRATEGY_BALANCED to "BALANCED",
            android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY to "HIGH_QUALITY")
        val ms = names.keys.associateWith { ArrayList<Long>() }
        val pagesBy = HashMap<Int, Int>()
        ChapterLayout(0, doc, 1000, TextPaint(), prefs)  // прогрев
        repeat(5) {
            for (s in names.keys) {
                val t0 = System.nanoTime()
                val cl = ChapterLayout(0, doc, 1000, TextPaint(), prefs, breakStrategy = s)
                pagesBy[s] = cl.pages(1800).size
                ms[s]!! += (System.nanoTime() - t0) / 1_000_000
            }
        }
        val msg = names.entries.joinToString(" | ") { (s, n) -> "$n: median ${ms[s]!!.sorted()[2]} мс ${ms[s]} страниц ${pagesBy[s]}" } +
            " | символов ${doc.length}"
        android.util.Log.i("TypoMeasure", msg)
    }

    @Test fun pageAtUnknownChapterReturnsNullThenReady() {
        val doc = book(30, 5)
        val ready = AtomicInteger()
        val bp = pages(doc) { ready.incrementAndGet() }
        val x = doc.chapters[29].paras[2].start + 3
        val first = bp.pageAt(x)
        if (first == null) {
            val end = System.currentTimeMillis() + 15000
            while (ready.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue("onReady не вызван", ready.get() > 0)
        }
        assertNotNull(bp.pageAt(x))
    }

    /** Японский смайлик не разорван ни на какой ширине, хоть с пробелами внутри; шире строки - рвется. */
    @Test fun kaomojiIsWhole() {
        val faces = listOf("(ಥ ﹏ ಥ)", "( ´ ・ ω ・ ` )", "(-_-;)"); val text = faces.joinToString(" ") { "Он долго молчал $it и вышел." }
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("c", listOf(Para(ParaKind.TEXT, text, emptyList(), emptyList(), 0)))), emptyMap(), null)
        for (w in 420..900 step 20) { val l = ChapterLayout(0, doc, w, TextPaint(), prefs).layouts[0]
            for (f in faces) { val at = text.indexOf(f); assertEquals("$f на $w", l.getLineForOffset(at), l.getLineForOffset(at + f.length - 1)) } }
        assertTrue(ChapterLayout(0, doc, 100, TextPaint(), prefs).layouts[0].lineCount > 6)
    }

    /** Номер в главе: первая и последняя страницы каждой, всего столько, сколько в ней страниц. */
    @Test fun pageInsideChapter() {
        val doc = book(3, 12); val bp = pages(doc); awaitPage(bp, 0); val end = System.currentTimeMillis() + 15000
        while (bp.estimated()) { assertTrue("не сверстано", System.currentTimeMillis() < end); Thread.sleep(20) }
        val all = generateSequence(bp.pageAt(0)) { bp.next(it) }.toList().groupBy { bp.chapterAt(it.startOffset) }
        assertEquals(3, all.size); for (c in all.values) assertEquals(List(c.size) { it + 1 to c.size }, c.map { bp.inChapter(it) })
    }

    @Test fun playingLaysOutOnlyTwoChapters() {
        val doc = book(10, 8)
        val bp = pages(doc)
        bp.screenOn = false  // позиция задается до начала верстки, как в приложении
        bp.pageAt(doc.chapters[3].paras[1].start)
        bp.playing = true
        bp.screenOn = true
        awaitPage(bp, doc.chapters[3].paras[1].start)
        val end = System.currentTimeMillis() + 15000
        while (bp.laidOutChapters != setOf(3, 4) && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(600)
        assertEquals(setOf(3, 4), bp.laidOutChapters)
        bp.playing = false
        val end2 = System.currentTimeMillis() + 20000
        while (bp.laidOutChapters.size < 10 && System.currentTimeMillis() < end2) Thread.sleep(20)
        assertEquals(10, bp.laidOutChapters.size)
        assertFalse(bp.estimated())
    }

    @Test fun screenOffLaysOutNothing() {
        val doc = book(4, 5)
        val bp = pages(doc)
        bp.screenOn = false
        Thread.sleep(100)
        bp.pageAt(doc.chapters[2].paras[0].start)
        Thread.sleep(500)
        assertTrue(bp.laidOutChapters.isEmpty())
        bp.screenOn = true
        awaitPage(bp, doc.chapters[2].paras[0].start)
    }

    @Test fun neighborLayoutsPreparedInBackground() {
        val doc = book(8, 6)
        val ready = AtomicInteger()
        val bp = pages(doc) { ready.incrementAndGet() }
        val x = doc.chapters[4].paras[1].start
        awaitPage(bp, x)
        val end = System.currentTimeMillis() + 15000
        while (bp.laidOutChapters.size < 8 && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(500)
        val p4 = bp.pageAt(x)!!
        val p5 = bp.pageAt(doc.chapters[5].paras[0].start)!!
        val p6 = bp.pageAt(doc.chapters[6].paras[0].start)!!
        bp.pageAt(x); Thread.sleep(800)
        bp.layoutFor(p4); bp.layoutFor(p5)  // соседи готовы в фоне
        Thread.sleep(800)                   // фокус 5: фон достроил главу 6
        bp.layoutFor(p6)
        assertEquals(0, bp.syncBuilds.get())
        bp.close()
    }

    /** Далекий переход: страница готова вместе с версткой своей главы, на главном потоке ее не собирают. */
    @Test fun farJumpBuildsInBackground() {
        val doc = book(40, 6); val bp = pages(doc)
        awaitPage(bp, doc.chapters[1].paras[0].start)
        for (c in listOf(35, 2, 20)) { val x = doc.chapters[c].paras[3].start; val p = awaitPage(bp, x)
            val end = System.currentTimeMillis() + 15_000; while (bp.layoutIfReady(p) == null && System.currentTimeMillis() < end) Thread.sleep(5)   // как ReaderActivity.show
            bp.layoutFor(p) }
        assertEquals(0, bp.syncBuilds.get())
        bp.close()
    }

    /** Страницы глав уже посчитаны: верстается сначала та глава, которую ждут, соседи после. */
    @Test fun farJumpFirstOfNeighbours() {
        val doc = book(24, 30); val bp = pages(doc); fun at(c: Int) = doc.chapters[c].paras[3].start
        awaitPage(bp, at(0))   // верстка начинается с просьбы
        var end = System.currentTimeMillis() + 120_000
        while (bp.laidOutChapters.size < 24 && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals("страницы всех глав", 24, bp.laidOutChapters.size)
        val before = awaitPage(bp, at(19)); awaitPage(bp, at(2)); Thread.sleep(500)
        assertNull(bp.layoutIfReady(before))
        end = System.currentTimeMillis() + 30_000; val p = bp.pageAt(at(20))!!
        while (bp.layoutIfReady(p) == null && System.currentTimeMillis() < end) if (bp.layoutIfReady(before) != null) { fail("сначала сосед"); break }
        assertNotNull(bp.layoutIfReady(p)); bp.close()
    }

    @Test fun onReadyNotAfterClose() {
        val doc = book(40, 6)
        val ready = AtomicInteger()
        val bp = pages(doc) { ready.incrementAndGet() }
        bp.pageAt(doc.chapters[20].paras[0].start)
        val end = System.currentTimeMillis() + 15000
        while (ready.get() < 3 && System.currentTimeMillis() < end) Thread.sleep(5)
        assertTrue("onReady не приходит", ready.get() >= 3)
        var atClose = 0
        // верстка еще идет (40 глав): часть onReady уже в очереди главного потока или будет поставлена после close
        InstrumentationRegistry.getInstrumentation().runOnMainSync { bp.close(); atClose = ready.get() }
        Thread.sleep(800)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals(atClose, ready.get())
    }

    @Test fun closeStopsThread() {
        val bp = pages(book(2, 3))
        assertTrue(bp.threadAlive)
        bp.close()
        val end = System.currentTimeMillis() + 3000
        while (bp.threadAlive && System.currentTimeMillis() < end) Thread.sleep(20)
        assertFalse(bp.threadAlive)
    }

    private fun <T> withImages(imgs: Map<String, Triple<Int, Int, Int>>, png: Boolean = false, f: (BookImageSource) -> T): T {
        val file = imageFb2(ctx, imgs, png)
        try { return BookImageSource(file).use(f) } finally { file.delete() }
    }

    @Test fun imageFitsPageWidth() = withImages(mapOf("big" to Triple(2000, 1000, RED), "small" to Triple(100, 50, RED))) { src ->
        val cl = ChapterLayout(0, docOf("Текст.", ImageRef("#big", ""), ImageRef("#small", "")), 600, TextPaint(), prefs, src, 2000)
        val big = cl.image(1)!!; val small = cl.image(2)!!
        assertTrue("ширина ${big.w}", big.w in 560..600)
        assertEquals(big.w / 2f, big.h.toFloat(), 1f)
        (100 * ctx.resources.displayMetrics.density).toInt().let { assertEquals(it, small.w); assertEquals(it / 2f, small.h.toFloat(), 1f) }  // не больше натуральной с плотностью экрана
        assertEquals(big.h + 2 * cl.imagePad, cl.lineBottom(1, 0))
        assertNull(cl.image(0))
    }

    @Test fun tallImageScaledToPage() = withImages(mapOf("tall" to Triple(600, 3000, RED))) { src ->
        val cl = ChapterLayout(0, docOf("Текст.", ImageRef("#tall", ""), "Текст после."), 600, TextPaint(), prefs, src, 900)
        val b = cl.image(1)!!
        val line = cl.layouts[0].getLineBottom(0)
        assertTrue("блок ${cl.lineBottom(1, 0)} выше ${900 - line}", cl.lineBottom(1, 0) <= 900 - line)
        assertEquals(b.h / 5f, b.w.toFloat(), 1f)
        val with = cl.pages(900).filter { 1 in it.span.firstPara..it.span.lastPara }
        assertEquals("картинка разрезана: $with", 1, with.size)
    }

    @Test fun imageMovesToNextPageWhole() = withImages(mapOf("m" to Triple(400, 300, RED))) { src ->
        val text = List(12) { words.joinToString(" ") }.joinToString(" ")
        val doc = docOf(text, ImageRef("#m", ""), "После.")
        val cl = ChapterLayout(0, doc, 600, TextPaint(), prefs, src, 2000)
        val textH = cl.lineBottom(0, cl.layouts[0].lineCount - 1)
        assertTrue(cl.lineBottom(1, 0) > 100)
        val pg = cl.pages(textH + 100)
        assertEquals("на первой странице не только текст: ${pg[0]}", 0, pg[0].span.lastPara)
        val p2 = pg.first { 1 in it.span.firstPara..it.span.lastPara }
        assertEquals(1, p2.span.firstPara); assertEquals(0, p2.span.firstLine)
        assertEquals(doc.chapters[0].paras[1].start, p2.startOffset)
    }

    private fun awaitBitmap(bp: BookPages, b: ImageBox): android.graphics.Bitmap {
        val end = System.currentTimeMillis() + 5000
        while (bp.bitmap(b) == null && System.currentTimeMillis() < end) Thread.sleep(10)
        return bp.bitmap(b) ?: throw AssertionError("не загрузилась $b")
    }

    /** Пять картинок во всю страницу, кэш на три страницы RGB_565: JPEG не ужимается, четвертая вытесняет первую. */
    @Test fun lruEvictsOldBitmaps() = withImages(('a'..'e').associate { "$it" to Triple(600, 800, RED) }) { src ->
        val doc = docOf(*('a'..'e').map { ImageRef("#$it", "") }.toTypedArray())
        val bp = BookPages(doc, 600, 900, prefs, TextPaint(), {}, src)
        try {
            val cl = bp.layoutFor(awaitPage(bp, 0))
            val boxes = (0..4).map { cl.image(it)!! }
            bp.bitmaps.resize(3 * 600 * 900 * 2)
            for (b in boxes) assertEquals("JPEG ужат", b.w, awaitBitmap(bp, b).width)
            assertNull("старая не вытеснена", bp.bitmaps.get(boxes[0]))
            assertNotNull(bp.bitmaps.get(boxes[4]))
            assertTrue("${bp.bitmaps.size()} > ${bp.bitmaps.maxSize()}", bp.bitmaps.size() <= bp.bitmaps.maxSize())
        } finally { bp.close() }
    }

    /** Источник бросает OutOfMemoryError в точке [where] столько раз, сколько стоит в возвращенном счетчике. */
    private fun oomAt(src: BookImageSource, where: String, times: Int) = AtomicInteger(times).also { n ->
        src.fault = { if (it == where && n.get() > 0 && n.getAndDecrement() > 0) throw OutOfMemoryError("test") }
    }
    private fun awaitDecodes(bp: BookPages, n: Int) {
        val end = System.currentTimeMillis() + 5000
        while (bp.decodes.get() < n && System.currentTimeMillis() < end) Thread.sleep(10)
        Thread.sleep(100)  // счетчик растет до самого декода
    }

    /** Нехватка памяти при чтении байтов - временный сбой: картинка появляется на следующей отрисовке. Три подряд -
     *  картинка битая, декодов больше нет, поток картинок жив и грузит следующую. */
    @Test fun oomInBytesIsTemporaryAndBounded() = withImages(listOf("a", "b", "c").associateWith { Triple(300, 200, RED) }) { src ->
        val bp = BookPages(docOf(ImageRef("#a", ""), ImageRef("#b", ""), ImageRef("#c", "")), 600, 900, prefs, TextPaint(), {}, src)
        try {
            val cl = bp.layoutFor(awaitPage(bp, 0))
            val (a, b, c) = (0..2).map { cl.image(it)!! }
            oomAt(src, "bytes", 1)
            assertNull(bp.bitmap(a)); awaitDecodes(bp, 1)
            assertNull("после OOM картинка не должна быть готова", bp.bitmaps.get(a))
            assertNotNull("после OOM картинка не появилась", awaitBitmap(bp, a))
            assertEquals(2, bp.decodes.get())
            val left = oomAt(src, "bytes", 10)
            repeat(10) { bp.bitmap(b); Thread.sleep(60) }
            assertEquals("декодов не три попытки", 5, bp.decodes.get())
            assertEquals(7, left.getAndSet(0))
            assertNull(bp.bitmap(b))
            assertNotNull("поток картинок не пережил отказ", awaitBitmap(bp, c))
        } finally { bp.close() }
    }

    /** Удачная загрузка обнуляет счет сбоев: редкие OOM за жизнь книги не блокируют хорошую картинку. */
    @Test fun successResetsOomCount() = withImages(mapOf("a" to Triple(300, 200, RED))) { src ->
        val bp = BookPages(docOf(ImageRef("#a", "")), 600, 900, prefs, TextPaint(), {}, src)
        try {
            val a = bp.layoutFor(awaitPage(bp, 0)).image(0)!!
            oomAt(src, "bytes", 2)
            for (n in 1..2) { assertNull(bp.bitmap(a)); awaitDecodes(bp, n) }
            awaitBitmap(bp, a)
            bp.bitmaps.evictAll()
            oomAt(src, "bytes", 1)
            assertNull(bp.bitmap(a)); awaitDecodes(bp, 4)
            awaitBitmap(bp, a)
            assertEquals(5, bp.decodes.get())
        } finally { bp.close() }
    }

    /** Между двумя relayout размер картинки не меняется: OOM в size() при разбивке, потом layout главы выселен и собран
     *  заново уже с памятью - высоты блоков и страницы прежние. */
    @Test fun oomInSizeKeepsPagesAndLayoutInStep() {
        for (where in listOf("bytes", "index", "size")) withImages(mapOf("a" to Triple(600, 800, RED))) { src ->
            val left = oomAt(src, where, 100)
            val text = book(4, 6) { if (it == 2) ParaKind.IMAGE else ParaKind.TEXT }
            val doc = text.copy(images = mapOf(text.chapters[0].paras[2].start to ImageRef("#a", "")))
            val bp = BookPages(doc, 600, 900, prefs, TextPaint(), {}, src)
            try {
                val old = bp.layoutFor(awaitPage(bp, 0))
                assertNull(old.image(2))
                val end = System.currentTimeMillis() + 15000
                while (bp.estimated() && System.currentTimeMillis() < end) Thread.sleep(20)
                assertFalse(bp.estimated())
                left.set(0)
                bp.pageAt(doc.chapters[3].paras[0].start)  // глава 0 больше не сосед: ее layout выселен
                val p0 = bp.pageAt(0)!!
                val cl = bp.layoutFor(p0)
                assertNotSame("layout не выселялся", old, cl)
                fun heights(l: ChapterLayout) = l.paras.indices.map { l.lineBottom(it, l.layouts[it].lineCount - 1) }
                assertEquals("$where: высоты блоков", heights(old), heights(cl))
                assertEquals("$where: страницы", cl.pages(900), generateSequence(p0) { bp.next(it) }.takeWhile { it.chapter == 0 }.toList())
                bp.relayout(600, 900)
                val p = awaitPage(bp, 0)
                val fresh = bp.layoutFor(p)
                assertNotNull("$where: картинка не нашлась после relayout", fresh.image(2))
                assertEquals("$where: страницы после relayout", fresh.pages(900), generateSequence(p) { bp.next(it) }.takeWhile { it.chapter == 0 }.toList())
            } finally { bp.close() }
        }
    }

    /** Нехватка памяти в size() на верстке: сейчас заглушка, после relayout картинка. */
    @Test fun oomInSizeShowsImageOnNextRelayout() {
        for (where in listOf("bytes", "size")) withImages(mapOf("a" to Triple(300, 200, RED))) { src ->
            val left = oomAt(src, where, 100)  // вся первая верстка без памяти
            val bp = BookPages(docOf(ImageRef("#a", "")), 600, 900, prefs, TextPaint(), {}, src)
            try {
                assertNull(bp.layoutFor(awaitPage(bp, 0)).image(0))
                left.set(0)
                bp.relayout(600, 900)
                val box = bp.layoutFor(awaitPage(bp, 0)).image(0)
                assertNotNull("$where: картинка не нашлась после relayout", box)
                awaitBitmap(bp, box!!)
            } finally { bp.close() }
        }
    }

    /** Десять relayout подряд с нехваткой памяти в size(): три попытки, поток верстки жив. */
    @Test fun oomInSizeIsBounded() {
        for (where in listOf("bytes", "size")) withImages(mapOf("a" to Triple(300, 200, RED))) { src ->
            oomAt(src, where, 10)
            val bp = BookPages(docOf(ImageRef("#a", "")), 600, 900, prefs, TextPaint(), {}, src)
            try {
                repeat(10) { assertNull(bp.layoutFor(awaitPage(bp, 0)).image(0)); bp.relayout(600, 900) }
                awaitPage(bp, 0)
                assertEquals("$where: попыток не три", 3, src.sizeComputes)
            } finally { bp.close() }
        }
    }

    /** Заголовок читается, пиксели битые (WebP с испорченным телом): отказ с первого раза, без повторов. */
    @Test fun corruptPixelsFailAtOnce() {
        val bmp = android.graphics.Bitmap.createBitmap(300, 200, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(RED) }
        @Suppress("DEPRECATION")
        val bytes = java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.WEBP, 90, it) }.toByteArray()
        // чанк "VP8 ": 8 байт заголовка чанка и 10 байт заголовка кадра с размерами целы, дальше мусор
        for (i in String(bytes, Charsets.ISO_8859_1).indexOf("VP8 ") + 18 until bytes.size) bytes[i] = -1
        assertEquals(300 to 200, BookImages.size(bytes))
        assertNull("порча не сломала декод", BookImages.decode(bytes, 300, 200))
        val file = File.createTempFile("pages", ".fb2", ctx.cacheDir)
        try {
            file.writeText("<FictionBook><body/><binary id=\"a\">${android.util.Base64.encodeToString(bytes, 0)}</binary></FictionBook>")
            BookImageSource(file).use { src ->
                val bp = BookPages(docOf(ImageRef("#a", "")), 600, 900, prefs, TextPaint(), {}, src)
                try {
                    val a = bp.layoutFor(awaitPage(bp, 0)).image(0)!!
                    repeat(6) { assertNull(bp.bitmap(a)); Thread.sleep(60) }
                    assertEquals(1, bp.decodes.get())
                } finally { bp.close() }
            }
        } finally { file.delete() }
    }

    /** close приходит между проверкой closed и записью в кэш: Bitmap не остается ни в кэше, ни в oversized. */
    @Test fun closeBetweenCheckAndPut() {
        for (max in listOf(12 shl 20, 1)) withImages(mapOf("a" to Triple(300, 200, RED))) { src ->
            val bp = BookPages(docOf(ImageRef("#a", "")), 600, 900, prefs, TextPaint(), {}, src)
            val a = bp.layoutFor(awaitPage(bp, 0)).image(0)!!
            bp.bitmaps.resize(max)
            val closer = Thread { bp.close() }
            bp.beforePut = { closer.start(); closer.join(300) }  // под замком close ждет, без замка успел бы закончиться
            assertNull(bp.bitmap(a))
            awaitDecodes(bp, 1)
            closer.join(5000)
            Thread.sleep(300)
            assertFalse(closer.isAlive)
            assertNull("кэш $max: Bitmap пережил close", bp.bitmap(a))
            assertEquals(0, bp.bitmaps.size())
        }
    }

    /** close: декод, закончившийся после close, в кэш не попадает; Bitmap вне кэша (oversized) отпускается. */
    @Test fun closeDropsLateDecodeAndOversized() = withImages(mapOf("a" to Triple(300, 200, RED), "b" to Triple(300, 200, RED))) { src ->
        val bp = BookPages(docOf(ImageRef("#a", ""), ImageRef("#b", "")), 600, 900, prefs, TextPaint(), {}, src)
        val cl = bp.layoutFor(awaitPage(bp, 0))
        val a = cl.image(0)!!; val b = cl.image(1)!!
        bp.bitmaps.resize(1)  // любой Bitmap больше всего кэша: держится вне его
        assertNotNull(awaitBitmap(bp, a))
        assertEquals(0, bp.bitmaps.size())
        val hold = java.util.concurrent.CountDownLatch(1); val held = java.util.concurrent.CountDownLatch(1)
        Thread { synchronized(src) { held.countDown(); hold.await() } }.start()
        held.await()
        bp.bitmaps.resize(12 shl 20)
        assertNull(bp.bitmap(b))  // декод ждет источник
        Thread.sleep(100)
        bp.close()
        hold.countDown()
        Thread.sleep(500)
        assertNull("oversized пережил close", bp.bitmap(a))
        assertNull("декод после close попал в кэш", bp.bitmaps.get(b))
        assertEquals(0, bp.bitmaps.size())
    }

    /** PNG во всю страницу (ARGB) больше трети маленького кэша: ужимается под бюджет страницы, ложится в кэш и больше
     *  не декодируется, сколько ни перерисовывай. */
    @Test fun hugeImageNotRedecoded() = withImages(mapOf("p" to Triple(600, 800, RED)), png = true) { src ->
        val bp = BookPages(docOf(ImageRef("#p", "")), 600, 900, prefs, TextPaint(), {}, src)
        try {
            val b = bp.layoutFor(awaitPage(bp, 0)).image(0)!!
            bp.bitmaps.resize(1 shl 20)
            assertTrue(b.w * b.h * 4 > bp.bitmaps.maxSize() / 3)
            val bmp = awaitBitmap(bp, b)
            assertTrue("${bmp.allocationByteCount} > трети кэша", bmp.allocationByteCount <= bp.bitmaps.maxSize() / 3)
            assertEquals(b.w / b.h.toFloat(), bmp.width / bmp.height.toFloat(), 0.02f)
            val end = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < end) { assertNotNull(bp.bitmap(b)); Thread.sleep(20) }
            assertEquals(1, bp.decodes.get())
        } finally { bp.close() }
    }

    private fun noted(n: Int): BookDoc {
        var off = 0
        val paras = List(n) { i -> val w = List(45) { words[(it + i) % words.size] }; val t = (w.take(9) + "слово[$i]" + w.drop(9)).joinToString(" ")
            Para(ParaKind.TEXT, t, emptyList(), listOf(NoteRef(t.indexOf("[$i]") + "[$i]".length, "n$i", "[$i]")), off).also { off += t.length + 1 } }
        return BookDoc("t", "a", "ru", listOf(Chapter("c", paras)), List(n) { "n$it" to listOf(Para(ParaKind.TEXT, List(14) { k -> words[k % words.size] }.joinToString(" "), emptyList(), emptyList(), 0)) }.toMap(), null)
    }

    /** Глава с 200 сносками верстается не дольше, чем в полтора раза; выключено - страницы прежние, включено - без дыр. */
    @Test fun pageNotesLayoutTime() {
        val doc = noted(200)
        fun pass(on: Boolean): Pair<Long, List<Page>> { prefs.pageNotes = on; val t = System.nanoTime(); val p = ChapterLayout(0, doc, 600, TextPaint(), prefs, null, 900).pages(900); return System.nanoTime() - t to p }
        pass(true); val off = ArrayList<Long>(); val on = ArrayList<Long>()
        repeat(5) { off += pass(false).first; on += pass(true).first }
        android.util.Log.i("ChapterLayoutDeviceTest", "200 сносок: без них ${off.min() / 1_000_000} мс, с ними ${on.min() / 1_000_000} мс")
        val pg = pass(true).second
        for (i in 1 until pg.size) assertEquals(pg[i - 1].endOffset, pg[i].startOffset)
        assertEquals(doc.length, pg.last().endOffset)
        assertTrue("${on.min()} и ${off.min()}", on.min() < off.min() * 1.5)
    }

    /** Размер сносок от размера текста; без настройки 80 %. */
    @Test fun noteSizeFollowsSetting() {
        prefs.pageNotes = true; prefs.fontSizeSp = 20f
        fun ratio(): Float { val cl = ChapterLayout(0, noted(3), 600, TextPaint(), prefs, null, 900); val p = cl.pages(900)[0]; return cl.feet(p.span, 900)[0].layout.paint.textSize / cl.layouts[0].paint.textSize }
        assertEquals(0.8f, ratio(), 1e-3f); prefs.noteSize = 100; assertEquals(1f, ratio(), 1e-3f); prefs.noteSize = 70; assertEquals(0.7f, ratio(), 1e-3f)
    }

    /** Лежа и крупно: текста книги на странице не меньше трех строк. */
    @Test fun lowWindowKeepsText() {
        prefs.pageNotes = true; prefs.fontSizeSp = 40f; prefs.widows = false
        val h = (5.5f * 1.2f * ParaStyles.emPx(ctx, prefs) * prefs.effLineSpacing).toInt()
        val cl = ChapterLayout(0, noted(12), 1800, TextPaint(), prefs, null, h)
        val pg = cl.pages(h); assertTrue(pg.size > 5)
        for (p in pg.dropLast(1)) p.span.run { val n = (firstPara..lastPara).sumOf { cl.layouts[it].lineCount } - firstLine - (cl.layouts[lastPara].lineCount - endLine); assertTrue("$p: строк $n", n >= 3) }
    }
}

internal const val RED = 0xFFFF0000.toInt()

/** fb2 во временном файле только с картинками: id -> (ширина, высота, цвет заливки), JPEG или PNG. */
internal fun imageFb2(ctx: Context, imgs: Map<String, Triple<Int, Int, Int>>, png: Boolean = false): File {
    val sb = StringBuilder("<FictionBook><body/>")
    for ((id, t) in imgs) {
        val b = android.graphics.Bitmap.createBitmap(t.first, t.second, android.graphics.Bitmap.Config.RGB_565).apply { eraseColor(t.third) }
        val fmt = if (png) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG
        val bytes = java.io.ByteArrayOutputStream().also { b.compress(fmt, 90, it) }.toByteArray()
        b.recycle()
        sb.append("<binary id=\"$id\">").append(android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT)).append("</binary>")
    }
    return File.createTempFile("pages", ".fb2", ctx.cacheDir).also { it.writeText(sb.append("</FictionBook>").toString()) }
}

/** Глава из абзацев: String - TEXT, ImageRef - IMAGE (картинка в BookDoc.images). */
internal fun docOf(vararg ps: Any): BookDoc {
    var off = 0
    val images = HashMap<Int, ImageRef>()
    val paras = ps.map { x ->
        if (x is ImageRef) Para(ParaKind.IMAGE, "", emptyList(), emptyList(), off).also { images[off] = x; off += 1 }
        else (x as String).let { t -> Para(ParaKind.TEXT, t, emptyList(), emptyList(), off).also { off += t.length + 1 } }
    }
    return BookDoc("t", "a", "ru", listOf(Chapter("c", paras)), emptyMap(), null, images)
}
