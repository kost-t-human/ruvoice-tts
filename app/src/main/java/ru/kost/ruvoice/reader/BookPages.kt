package ru.kost.ruvoice.reader

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.text.TextPaint
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.book.BookDoc
import java.util.concurrent.ConcurrentHashMap

/**
 * Страницы книги. Главы верстаются на одном фоновом потоке; StaticLayout держатся у текущей главы и двух соседних,
 * у остальных только списки страниц (смещения). Читает (playing): только текущая глава и следующая.
 * Погашенный экран: верстки нет.
 */
class BookPages(
    private val doc: BookDoc, width: Int, height: Int,
    private val prefs: ReadingPrefs, private val paint: TextPaint, private val onReady: () -> Unit,
) {
    @Volatile private var width = width
    @Volatile private var height = height
    @Volatile private var generation = 0
    @Volatile private var focus = 0
    @Volatile var playing = false
        set(v) { field = v; pump() }
    @Volatile var screenOn = true
        set(v) { field = v; pump() }

    private val pagesBy = ConcurrentHashMap<Int, List<Page>>()
    private val layoutsBy = HashMap<Int, ChapterLayout>()  // под synchronized(layoutsBy)
    private val thread = HandlerThread("book-layout", Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    @VisibleForTesting val laidOutChapters: Set<Int> get() = pagesBy.keys.toSet()
    /** tid потока верстки (android.os.Process.myTid() внутри него). */
    @VisibleForTesting val layoutThreadId: Int = thread.threadId

    private val nonEmpty = doc.chapters.indices.filter { doc.chapters[it].paras.isNotEmpty() }
    private fun chapterOf(offset: Int) = doc.paraAt(offset).first

    private val task: Runnable = Runnable {
        if (!screenOn) return@Runnable
        val gen = generation
        val c = nextToLayout() ?: return@Runnable
        val w = width; val h = height
        val cl = ChapterLayout(c, doc, w, paint, prefs)
        val pg = cl.pages(h)
        if (gen == generation) {
            pagesBy[c] = pg
            synchronized(layoutsBy) { if (Math.abs(c - focus) <= 1) layoutsBy[c] = cl }
            main.post(onReady)
        }
        handler.post(task)
    }

    private fun nextToLayout(): Int? {
        val f = focus
        val order = if (playing) listOf(f, f + 1) else nonEmpty.sortedBy { Math.abs(it - f) }.sortedBy { if (it < f) 1 else 0 }
        return order.firstOrNull { it in nonEmpty && !pagesBy.containsKey(it) }
    }

    private fun pump() { handler.removeCallbacks(task); handler.post(task) }

    private fun setFocus(c: Int) {
        if (c == focus) return
        focus = c
        synchronized(layoutsBy) { layoutsBy.keys.retainAll { Math.abs(it - c) <= 1 } }
        pump()
    }

    fun pageAt(offset: Int): Page? {
        val c = chapterOf(offset)
        setFocus(c)
        val pg = pagesBy[c]
        if (pg == null) { pump(); return null }
        var lo = 0; var hi = pg.size - 1
        while (lo < hi) { val m = (lo + hi + 1) ushr 1; if (pg[m].startOffset <= offset) lo = m else hi = m - 1 }
        return pg.getOrNull(lo)
    }

    fun layoutFor(p: Page): ChapterLayout {
        setFocus(p.chapter)
        synchronized(layoutsBy) { layoutsBy[p.chapter] }?.let { return it }
        val cl = ChapterLayout(p.chapter, doc, width, paint, prefs)
        synchronized(layoutsBy) { layoutsBy[p.chapter] = cl }
        return cl
    }

    private fun index(p: Page): Int = pagesBy[p.chapter]?.indexOfFirst { it.startOffset == p.startOffset } ?: -1

    fun next(p: Page): Page? {
        val pg = pagesBy[p.chapter] ?: return null
        val i = index(p)
        if (i in 0 until pg.size - 1) return pg[i + 1]
        val c = nonEmpty.firstOrNull { it > p.chapter } ?: return null
        setFocus(c); pump()
        return pagesBy[c]?.firstOrNull()
    }

    fun prev(p: Page): Page? {
        val pg = pagesBy[p.chapter] ?: return null
        val i = index(p)
        if (i > 0) return pg[i - 1]
        val c = nonEmpty.lastOrNull { it < p.chapter } ?: return null
        setFocus(c); pump()
        return pagesBy[c]?.lastOrNull()
    }

    /** Проценты 0..100 по смещению. */
    fun percent(offset: Int): Float = if (doc.length == 0) 0f else 100f * offset.coerceIn(0, doc.length) / doc.length

    fun estimated(): Boolean = !nonEmpty.all { pagesBy.containsKey(it) }

    /** (номер, всего). Пока не сверстано все, оценка по среднему числу символов на страницу; null, если не сверстано ничего. */
    fun number(p: Page): Pair<Int, Int>? {
        if (!estimated()) {
            var before = 0; var total = 0
            for (c in nonEmpty) { val n = pagesBy[c]!!.size; if (c < p.chapter) before += n; total += n }
            val i = index(p)
            return if (i < 0) null else (before + i + 1) to total
        }
        val laid = pagesBy.values.flatten()
        if (laid.isEmpty()) return null
        val avg = laid.sumOf { it.endOffset - it.startOffset }.toDouble() / laid.size
        val total = Math.ceil(doc.length / avg).toInt().coerceAtLeast(1)
        return ((p.startOffset / avg).toInt() + 1).coerceAtMost(total) to total
    }

    fun relayout(width: Int, height: Int) {
        this.width = width; this.height = height
        generation++
        pagesBy.clear()
        synchronized(layoutsBy) { layoutsBy.clear() }
        pump()
    }
}
