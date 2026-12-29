package ru.kost.ruvoice.reader

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.text.TextPaint
import android.util.LruCache
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.BookImages
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.sqrt

/** Сколько страниц в книге длиной [length], пока сверстаны не все: оценка берется один раз, на первой разумной выборке, и
 *  дальше стоит, иначе номера прыгали бы с каждой новой главой. [known] - итог прошлой верстки с тем же видом, 0 - нет. */
class PageGuess(private val length: Int, known: Int) {
    /** Страниц в книге, 0 - судить рано. */
    @Volatile var total = known; private set
    private var chars = 0L; private var pages = 0; private var full = 0

    /** Сверстана еще глава. Последняя страница главы неполная, титул и эпиграф - целиком: по ним одним книга вышла бы
     *  вдвое длиннее. */
    fun add(chapter: List<Page>) {
        if (total > 0) return
        chars += chapter.sumOf { it.endOffset - it.startOffset }; pages += chapter.size; full += chapter.size - 1
        if (full >= 3 || pages >= 10) total = ceil(length.toDouble() * pages / chars.coerceAtLeast(1)).toInt().coerceIn(1, length.coerceAtLeast(1))
    }
    /** (номер, всего) страницы с местом [offset]. */
    fun number(offset: Int): Pair<Int, Int>? = total.takeIf { it > 0 }?.let { ((offset.toLong() * it / length.coerceAtLeast(1)).toInt() + 1).coerceAtMost(it) to it }
    /** Обратное к [number]: первое место страницы [n]. */
    fun offsetOf(n: Int): Int = total.let { if (it == 0) 0 else (((n - 1L) * length + it - 1) / it).toInt() }
}

/**
 * Страницы книги. Главы верстаются на одном фоновом потоке; StaticLayout держатся у текущей главы и двух соседних,
 * у остальных только списки страниц (смещения). Читает (playing): только текущая глава и следующая.
 * Погашенный экран: верстки нет. Позицию (pageAt) задавать до playing = true, иначе фокус остается на главе 0.
 * Вызвать close() при закрытии книги. [images] (может быть null) закрывает хозяин, не BookPages.
 * [known] - число страниц прошлой верстки с тем же видом ([PageGuess]).
 */
class BookPages(
    val doc: BookDoc, width: Int, height: Int,
    private val prefs: ReadingPrefs, private val paint: TextPaint, private val onReady: () -> Unit,
    private val images: BookImageSource? = null, known: Int = 0,
) {
    @Volatile private var width = width
    @Volatile private var height = height
    @Volatile private var generation = 0
    /** Вид, которым верстается это поколение. Настройки меняют и за спиной, хоть посреди главы, а [relayout] еще впереди. Глава с новым видом среди
     *  страниц прежнего - это номера строк, которых в ней нет; а встать и ждать нельзя: листать станет нечего. */
    @Volatile private var look = prefs.still()
    @Volatile private var focus = 0
    /** Якорь позиции чтения (сквозное смещение): его меняет хозяин листанием и голосом, не перевесткой. После relayout
     *  (поворот, шрифт) страница берется через pageAt(anchor), а не от startOffset старой страницы: иначе при повороте
     *  туда и обратно позиция ползет к началу. */
    @Volatile var anchor = 0
    @Volatile var playing = false
        set(v) { field = v; pump() }
    @Volatile var screenOn = true
        set(v) { field = v; pump() }

    private val pagesBy = ConcurrentHashMap<Int, List<Page>>()
    private val heights = ConcurrentHashMap<Int, Int>()   // глава с просветом после нее, px
    private val layoutsBy = HashMap<Int, ChapterLayout>()  // под synchronized(layoutsBy)
    @Volatile private var guess = PageGuess(doc.length, known)  // add под synchronized(layoutsBy)
    private val thread = HandlerThread("book-layout", Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    @VisibleForTesting val laidOutChapters: Set<Int> get() = pagesBy.keys.toSet()
    /** tid потока верстки (android.os.Process.myTid() внутри него). */
    @VisibleForTesting val layoutThreadId: Int = thread.threadId

    /** Длина книги: конец последней страницы. */
    val length: Int get() = doc.length

    private val nonEmpty = doc.chapters.indices.filter { doc.chapters[it].paras.isNotEmpty() }
    private fun chapterOf(offset: Int) = doc.paraAt(offset).first

    /** Главы идут сплошным свитком: на экране их бывает несколько сразу. */
    @Volatile var flow = false
        set(v) { if (field != v) { field = v; pump() } }

    /** Глава [f] первой, дальше соседи. */
    private fun neighbors(f: Int): List<Int> {
        val at = listOfNotNull(f.takeIf { it in nonEmpty } ?: nonEmpty.firstOrNull { it >= f })
        return if (flow) at + near(nonEmpty.filter { it > f }) + near(nonEmpty.filter { it < f }.asReversed())
            else at + listOfNotNull(nonEmpty.lastOrNull { it < f }, nonEmpty.firstOrNull { it > f })
    }
    /** Первые из [chapters], пока в них не наберется три экрана: столько свиток показывает и держит готовым за краем главы. Считать
     * страницами нельзя: главы из одного заголовка - это страница каждая, а на экране их несколько, и свиток вставал перед ними. */
    private fun near(chapters: List<Int>): List<Int> {
        val out = ArrayList<Int>(); var tall = 0
        for (c in chapters) { out += c; tall += heights[c] ?: break; if (tall >= 3 * height || out.size == 24) break }
        return out
    }

    /** Одна единица работы: список страниц главы или недостающий layout соседа. null - делать нечего. */
    private fun nextWork(): Pair<Int, Boolean>? {  // (глава, true = только layout)
        val f = focus
        val next = nonEmpty.firstOrNull { it > f }
        // эту ждет экран, соседи - после нее
        if (pagesBy.containsKey(f) && synchronized(layoutsBy) { f !in layoutsBy }) return f to true
        val head = if (flow) neighbors(f) else listOfNotNull(f.takeIf { it in nonEmpty } ?: nonEmpty.firstOrNull { it >= f }, next)
        head.firstOrNull { !pagesBy.containsKey(it) }?.let { return it to false }
        val ln = synchronized(layoutsBy) { neighbors(f).firstOrNull { pagesBy.containsKey(it) && !layoutsBy.containsKey(it) } }
        if (ln != null) return ln to true
        if (playing) return null
        val prev = nonEmpty.lastOrNull { it < f }
        val rest = listOfNotNull(prev) + nonEmpty.filter { it > f && it != next }.sorted() + nonEmpty.filter { it < f && it != prev }.sortedDescending()
        return rest.firstOrNull { !pagesBy.containsKey(it) }?.let { it to false }
    }

    private val task: Runnable = Runnable {
        if (!screenOn) return@Runnable
        val gen = generation; val look = this.look
        val (c, layoutOnly) = nextWork() ?: return@Runnable
        // главу, которую ждет экран, - обычным потоком: фоновому рядом с загрузкой голоса достаются крохи процессора
        val nice = if (c == focus) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_BACKGROUND
        if (nice != Process.getThreadPriority(Process.myTid())) Process.setThreadPriority(nice)
        // this.: в инициализаторе свойства голое width - параметр конструктора (первоначальный размер), relayout его не меняет
        val w = this.width; val h = this.height
        val cl = ChapterLayout(c, doc, w, paint, look, images, h)
        val pg = if (layoutOnly) null else cl.pages(h)
        var ok = false
        synchronized(layoutsBy) {
            if (gen == generation) {
                ok = true; heights[c] = cl.height + cl.chapterGap
                if (pg != null) { pagesBy[c] = pg; guess.add(pg) }
                if (c in neighbors(focus)) layoutsBy[c] = cl
            }
        }
        if (ok && (pg != null || c == focus || flow)) main.post { if (!closed) onReady() }   // верстки одной главы ждет экран, перешедший в нее
        handler.post(task)
    }

    private fun pump() { handler.removeCallbacks(task); handler.post(task) }

    @Volatile private var closed = false

    /** Остановить поток верстки (при закрытии книги). onReady после close не приходит. */
    fun close() {
        // под imgLock: декод, закончившийся позже, увидит closed и в кэш не положит
        synchronized(imgLock) { closed = true; oversized = null; bitmaps.evictAll() }
        handler.removeCallbacksAndMessages(null); main.removeCallbacksAndMessages(null); thread.quitSafely()
        imgHandler.removeCallbacksAndMessages(null); imgThread.quitSafely()
    }

    /** Картинки страниц, декодируются на своем фоновом потоке. Кэш по байтам: max(12 МиБ, три страницы картинок во весь
     *  экран в RGB_565), не больше memoryClass/8. Картинки одной страницы ужимаются до maxSize/3 (см. decode), так что
     *  текущая и две заготовленные соседние помещаются. */
    @VisibleForTesting val bitmaps = object : LruCache<ImageBox, Bitmap>(cacheBytes(width, height)) {
        override fun sizeOf(key: ImageBox, value: Bitmap) = value.allocationByteCount
    }
    /** Без контекста (unit-тесты: prefs.ctx бросает) - 12 МиБ. */
    private fun cacheBytes(w: Int, h: Int): Int {
        val mc = runCatching { (prefs.ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass.toLong() shl 20 }
            .getOrNull() ?: return 12 shl 20
        return maxOf(12L shl 20, 3L * w * h * 2).coerceAtMost(mc / 8).toInt()
    }
    private val imgLock = Any()
    /** Bitmap больше всего кэша (кэш ужали после декода): держится вне кэша, пока его не сменит другой такой, иначе
     *  выселялся бы сразу и декодировался на каждой перерисовке. */
    @Volatile private var oversized: Pair<ImageBox, Bitmap>? = null
    private val loading: MutableSet<ImageBox> = java.util.Collections.newSetFromMap(ConcurrentHashMap())  // newKeySet только с API 24
    private val failed: MutableSet<ImageBox> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
    /** Временные сбои (нехватка памяти на байтах, размере, декоде или масштабе) подряд: после трех бокс в failed. */
    private val retries = ConcurrentHashMap<ImageBox, Int>()
    /** Крючок теста: между проверкой closed и записью Bitmap в кэш (поток картинок). */
    @VisibleForTesting @Volatile var beforePut: (() -> Unit)? = null
    private val imgThread = HandlerThread("book-images", Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
    private val imgHandler = Handler(imgThread.looper)
    /** Картинка загрузилась (главный поток): PageView перерисовывается. */
    @Volatile var onImageLoaded: (() -> Unit)? = null
    @VisibleForTesting val decodes = java.util.concurrent.atomic.AtomicInteger()
    @VisibleForTesting val decodesOnMain = java.util.concurrent.atomic.AtomicInteger()

    /** Bitmap блока из кэша; null - еще нет (загрузка поставлена в очередь) или не декодируется (SVG, битая). С любого потока. */
    fun bitmap(b: ImageBox): Bitmap? {
        bitmaps.get(b)?.let { return it }
        oversized?.let { if (it.first == b) return it.second }
        val src = images ?: return null
        if (closed || b in failed || !loading.add(b)) return null
        imgHandler.post {
            decodes.incrementAndGet()
            if (Looper.myLooper() == Looper.getMainLooper()) decodesOnMain.incrementAndGet()
            var put = false
            try {
                val bmp = if (closed) null else decode(src, b)
                if (bmp != null) synchronized(imgLock) {
                    if (closed) return@synchronized
                    beforePut?.invoke()
                    bmp.prepareToDraw()
                    if (bmp.allocationByteCount > bitmaps.maxSize()) oversized = b to bmp else bitmaps.put(b, bmp)
                    put = true; retries.remove(b)
                }
            } catch (e: OutOfMemoryError) { temporaryFailure(b) } catch (e: Throwable) { failed += b }  // поток картинок не падает
            finally { loading.remove(b) }  // после put: иначе bitmap() в промежутке поставил бы второй декод
            if (put) main.post { if (!closed) onImageLoaded?.invoke() }
        }
        return null
    }

    /** Временный сбой: повтор при следующей отрисовке (onImageLoaded не шлется, цикла перерисовок нет), третий - failed. */
    private fun temporaryFailure(b: ImageBox) { val n = (retries[b] ?: 0) + 1; retries[b] = n; if (n >= 3) failed += b }  // merge только с API 24

    /** Декод под бюджет страницы: байт на пиксель площади текста не больше maxSize/3 / площадь, то есть все картинки
     *  страницы вместе не больше трети кэша (на A32 JPEG в RGB_565 проходит без ужатия, PNG в ARGB ужимается в 1,4
     *  раза по стороне). Степень двойки берется наибольшая, при которой декод не меньше цели, остаток ужимается ровно до
     *  цели; рисуется растяжением до бокса. Нет записи, SVG, нечитаемый заголовок, битые пиксели - failed сразу; нехватка
     *  памяти где угодно (OutOfMemoryError наружу) - временный сбой. */
    private fun decode(src: BookImageSource, b: ImageBox): Bitmap? {
        val bytes = src.bytesOrOom(b.ref) ?: run { failed += b; return null }
        val (nw, nh) = BookImages.size(bytes) ?: run { failed += b; return null }  // SVG, битые
        val perPx = bitmaps.maxSize() / 3.0 / (width.toLong() * height).coerceAtLeast(1)
        val f = minOf(1.0, sqrt(perPx / if (BookImages.isJpeg(bytes)) 2 else 4))
        val tw = (b.w * f).toInt().coerceAtLeast(1); val th = (b.h * f).toInt().coerceAtLeast(1)
        var s = 1
        while (nw / (2 * s) >= tw && nh / (2 * s) >= th) s *= 2
        val raw = BookImages.decode(bytes, (nw + s - 1) / s, (nh + s - 1) / s) ?: run { failed += b; return null }
        return try {
            if (raw.width <= tw || raw.height <= th) raw
            else Bitmap.createScaledBitmap(raw, tw, th, true).also { if (it !== raw) raw.recycle() }
        } catch (e: OutOfMemoryError) { raw.recycle(); throw e }
    }
    @VisibleForTesting val threadAlive: Boolean get() = thread.isAlive
    /** Сколько раз layoutFor пришлось собирать главу на вызывающем потоке. */
    @VisibleForTesting val syncBuilds = java.util.concurrent.atomic.AtomicInteger()

    private fun setFocus(c: Int) {
        if (c == focus) return
        focus = c
        synchronized(layoutsBy) { val n = neighbors(c); layoutsBy.keys.retainAll { it in n } }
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
        val t0 = System.nanoTime()
        val cl = ChapterLayout(p.chapter, doc, width, paint, look, images, height)
        syncBuilds.incrementAndGet()
        android.util.Log.w("BookPages", "layoutFor: глава ${p.chapter} собрана синхронно за ${(System.nanoTime() - t0) / 1_000_000} мс")
        synchronized(layoutsBy) { layoutsBy[p.chapter] = cl }
        return cl
    }

    /** Layout главы страницы, если он уже готов; без синхронной сборки и без смены фокуса (заготовка соседней страницы). */
    fun layoutIfReady(p: Page): ChapterLayout? = synchronized(layoutsBy) { layoutsBy[p.chapter] }

    // --- свиток ---
    /** Глава [c], если она уже сверстана. */
    fun ready(c: Int): ChapterLayout? = synchronized(layoutsBy) { layoutsBy[c] }
    /** Глава с местом [offset]. */
    fun chapterAt(offset: Int): Int = chapterOf(offset)
    /** Свиток въехал в главу [c]: верстать от нее. */
    fun focusOn(c: Int) = setFocus(c)
    fun after(c: Int): Int? = nonEmpty.firstOrNull { it > c }
    fun before(c: Int): Int? = nonEmpty.lastOrNull { it < c }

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

    fun estimated(): Boolean = !nonEmpty.all { pagesBy.containsKey(it) }

    /** (номер, всего). Пока не сверстано все - оценка [PageGuess]; null - судить рано. Видно конец книги - последняя:
     *  верхняя строка свитка в это время бывает и на прошлой. */
    fun number(p: Page): Pair<Int, Int>? = number(if (p.endOffset >= doc.length) (doc.length - 1).coerceAtLeast(0) else p.startOffset)

    /** (номер, всего) в главе страницы. Главу верстают целиком: оценки тут не бывает. */
    fun inChapter(p: Page): Pair<Int, Int>? {
        val all = pagesBy[chapterOf(p.startOffset)] ?: return null
        val n = if (p.endOffset >= all.last().endOffset) all.size else all.indexOfLast { it.startOffset <= p.startOffset } + 1
        return n.coerceAtLeast(1) to all.size
    }

    /** Места [a] и [b] на одной странице. Глава еще не сверстана - нет. */
    fun onePage(a: Int, b: Int): Boolean {
        val c = chapterOf(a); val pages = pagesBy[c] ?: return false
        return c == chapterOf(b) && pages.indexOfLast { it.startOffset <= a } == pages.indexOfLast { it.startOffset <= b }
    }

    /** Номер страницы с местом [offset]; фокус верстки не меняет, в отличие от [pageAt]. */
    fun number(offset: Int): Pair<Int, Int>? {
        if (!estimated()) {
            val at = chapterOf(offset); var before = 0; var total = 0
            for (c in nonEmpty) { val n = pagesBy[c]!!.size; if (c < at) before += n; total += n }
            val i = pagesBy[at]?.indexOfLast { it.startOffset <= offset } ?: -1
            return if (i < 0) null else (before + i + 1) to total
        }
        return guess.number(offset)
    }

    /** Начало страницы с номером [n] от 1, обратное к [number]: до полной верстки по той же оценке. */
    fun offsetOf(n: Int): Int {
        if (estimated()) return guess.offsetOf(n).coerceIn(0, (doc.length - 1).coerceAtLeast(0))
        return nonEmpty.flatMap { pagesBy[it]!! }.let { all -> all[(n - 1).coerceIn(all.indices)].startOffset }
    }

    /** [known] - как в конструкторе, для нового вида. */
    fun relayout(width: Int, height: Int, known: Int = 0) {
        this.width = width; this.height = height; look = prefs.still()
        bitmaps.resize(cacheBytes(width, height))
        images?.forgetOoms()  // до generation++: верстка нового поколения видит один ответ size() до следующего relayout
        // первой верстается глава якоря, даже если фокус ушел к соседней заготовкой следующей страницы
        // focus до всего, generation++ последним под замком: задача, увидевшая новый generation, видит и новый focus,
        // и пустые pagesBy; старая задача под тем же замком либо успела положить результат (его сотрут), либо отвергнута
        focus = chapterOf(anchor)
        synchronized(layoutsBy) { pagesBy.clear(); heights.clear(); layoutsBy.clear(); guess = PageGuess(doc.length, known); generation++ }
        pump()
    }
}
