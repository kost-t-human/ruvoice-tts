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

    @Test fun hyphenationWorks() {
        assumeTrue(File("/system/usr/hyphen-data/hyph-ru.hyb").exists())
        prefs.hyphenate = true; prefs.justify = false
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

    @Test fun imageParagraphKeepsModelOffsets() {
        val doc = book(1, 12) { if (it == 3) ParaKind.IMAGE else ParaKind.TEXT }
        val pg = ChapterLayout(0, doc, 600, TextPaint(), prefs).pages(300)
        for (i in 1 until pg.size) assertEquals(pg[i - 1].endOffset, pg[i].startOffset)
        assertEquals(doc.length, pg.last().endOffset)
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
}
