package ru.kost.ruvoice.player

import android.util.Log
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Sink
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Кусок звука плеера. [ranges]: (сэмпл в куске, начало, конец слова в книге). [sourceStart]: начало куска в книге, есть и
 * без слов (число: подсветки нет, а место известно), -1 у тишины. [paraEnd]: пауза после абзаца, [last]: конец книги
 * (пустой кусок), с [error] - обрыв: звук до него доигрывается. [skip]: пустой кусок на месте предложения, которое не вышло
 * прочитать. [para]: начало абзаца в книге; -1 не из книги. */
class Chunk(val pcm: ShortArray, val speech: Boolean, val ranges: List<Triple<Int, Int, Int>>, val sourceStart: Int,
            val paraEnd: Boolean = false, val last: Boolean = false, val para: Int = -1, val skip: Boolean = false, val error: Throwable? = null)

/** Место на ленте: кусок [i], в нем сэмпл [at]. */
class Spot(val i: Int, val at: Int = 0)

/** Лента звука между синтезом и выводом с местом чтения. Впереди него готовое: put ждет, пока его больше [capacityMs]; кусок
 * длиннее запаса, когда впереди пусто, входит. Позади сыгранное, не больше [keepMs]: [seek] возвращает к нему без синтеза. */
class AudioQueue(capacityMs: Int, val sampleRate: Int, private val keepMs: Int = 0) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val items = ArrayDeque<Chunk>()
    private var pos = 0         // место чтения
    private var floor = 0       // с него начато чтение подряд: сюда поставил последний seek
    private var samples = 0L    // впереди
    private var behind = 0L     // позади
    private var waiting = 0     // put ждут места: очередь полна, даже если звука меньше запаса
    private var closed = false

    /** Сэмплов речи, поставленных за жизнь очереди (замер "накоплено 3000 мс"). */
    @Volatile var speechPut = 0L; private set

    @Volatile var capacityMs: Int = capacityMs
        set(v) { field = v; lock.withLock { changed.signalAll() } }

    val bufferedMs: Int get() = lock.withLock { (samples * 1000 / sampleRate).toInt() }

    fun isFull(): Boolean = lock.withLock { full() }
    private fun full() = waiting > 0 || samples * 1000 >= capacityMs.toLong() * sampleRate

    fun put(c: Chunk): Boolean = lock.withLock {
        while (!closed && samples > 0 && (samples + c.pcm.size) * 1000 > capacityMs.toLong() * sampleRate) {
            waiting++
            try { changed.await() } finally { waiting-- }
        }
        if (closed) return false
        items.addLast(c); samples += c.pcm.size
        if (c.speech) speechPut += c.pcm.size
        changed.signalAll()
        true
    }

    fun take(timeoutMs: Long): Chunk? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (pos == items.size && !closed && left > 0) left = changed.awaitNanos(left)
        items.getOrNull(pos)?.also { pos++; samples -= it.pcm.size; behind += it.pcm.size; trim(); changed.signalAll() }
    }

    /** Последний взятый остается всегда: к нему возвращаются пауза и таймер. */
    private fun trim() {
        while (pos > 1 && behind * 1000 > keepMs.toLong() * sampleRate) { behind -= items.removeFirst().pcm.size; pos--; floor = maxOf(0, floor - 1) }
    }

    /** Переставляет место чтения туда, что выберет [find] по ленте (в замке очереди: куски, начало чтения подряд, место чтения);
     * место внутри куска делит его на два. Null или закрыта: все как было, false. */
    fun seek(find: (List<Chunk>, Int, Int) -> Spot?): Boolean = lock.withLock {
        val s = find(items, floor, pos)
        if (s == null || closed) return false
        pos = s.i
        if (s.at > 0) { val (a, b) = Tape.split(items[pos], minOf(s.at, items[pos].pcm.size), sampleRate); items[pos] = a; items.add(++pos, b) }
        floor = pos
        behind = items.subList(0, pos).sumOf { it.pcm.size.toLong() }; samples = items.sumOf { it.pcm.size.toLong() } - behind
        trim(); changed.signalAll()
        true
    }

    /** Ждет готовности к выводу не дольше [timeoutMs]: впереди конец абзаца или книги, [minSpeech] кусков речи,
     * [minMs] звука (не больше запаса) или очередь полна. */
    fun awaitReady(minMs: Int, minSpeech: Int, timeoutMs: Long): Boolean = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!closed) {
            val ahead = items.subList(pos, items.size)
            if (ahead.isNotEmpty() && (ahead.any { it.paraEnd || it.last } || ahead.count { it.speech } >= minSpeech ||
                    samples * 1000 >= minOf(minMs, capacityMs).toLong() * sampleRate || full())) return true
            if (left <= 0) return false
            left = changed.awaitNanos(left)
        }
        false
    }

    fun close() = lock.withLock { closed = true; items.clear(); pos = 0; floor = 0; samples = 0; behind = 0; changed.signalAll() }
}

/** Где на ленте начинается то, к чему переходят. bare(a, b): в книге между a и b нечего читать (ни букв, ни цифр, ни картинок).
 * Null - на ленте этого нет или начало не определить: считать заново. */
object Tape {
    private const val FADE_MS = 5

    /** Начало предложения [s]: своим куском или с его первого слова внутри куска. Непрочитанное ([Chunk.skip]) готовым не считается. */
    fun sentence(items: List<Chunk>, s: Int, bare: (Int, Int) -> Boolean): Spot? {
        if (items.any { it.skip && it.sourceStart == s }) return null
        for ((i, c) in items.withIndex()) {
            if (c.sourceStart >= s) return Spot(i).takeIf { bare(s, c.sourceStart) }
            val w = c.ranges.firstOrNull { it.second >= s } ?: continue
            return Spot(i, w.first).takeIf { bare(s, w.second) }
        }
        return null
    }

    /** Первое, что звучит после сноски с меткой [note] (у ее слов начало и конец - сама метка). */
    fun afterNote(items: List<Chunk>, note: Int, bare: (Int, Int) -> Boolean): Spot? {
        fun mine(w: Triple<Int, Int, Int>) = w.second == note && w.third == note
        val i = items.indexOfLast { it.ranges.any(::mine) }
        if (i < 0) return null
        items[i].ranges.let { it.getOrNull(it.indexOfLast(::mine) + 1) }?.let { w -> return Spot(i, w.first).takeIf { bare(note, w.second) } }
        val k = (i + 1 until items.size).firstOrNull { items[it].sourceStart >= 0 } ?: return null
        val c = items[k]
        // место на самой метке без слов - число из сноски, она еще не кончилась
        val at = if (c.sourceStart > note) c.sourceStart else c.ranges.firstOrNull()?.second ?: return null
        return Spot(k).takeIf { !c.skip && bare(note, at) }
    }

    /** Кусок речи надвое по сэмплу [at]; стык сведен к нулю с обеих сторон. */
    fun split(c: Chunk, at: Int, sampleRate: Int): Pair<Chunk, Chunk> {
        val a = c.pcm.copyOfRange(0, at); val b = c.pcm.copyOfRange(at, c.pcm.size)
        val n = minOf(sampleRate * FADE_MS / 1000, a.size, b.size)
        for (k in 0 until n) { b[k] = (b[k] * k / n).toShort(); a[a.size - 1 - k] = (a[a.size - 1 - k] * k / n).toShort() }
        val (x, y) = c.ranges.partition { it.first < at }
        return Chunk(a, c.speech, x, c.sourceStart, para = c.para) to
            Chunk(b, c.speech, y.map { (t, s, e) -> Triple(t - at, s, e) }, y.firstOrNull()?.second ?: -1, para = c.para)
    }
}

object ChunkTiming {
    /** Сэмплы слов после растяжки куска с [oldLen] до [newLen] сэмплов: пропорционально. */
    fun scaleRanges(ranges: List<Triple<Int, Int, Int>>, oldLen: Int, newLen: Int): List<Triple<Int, Int, Int>> =
        if (oldLen == newLen || oldLen == 0) ranges else ranges.map { (at, s, e) -> Triple((at.toLong() * newLen / oldLen).toInt(), s, e) }
}

/** Звук задачи синтеза в очередь плеера: слова копятся до audio() и уходят с его куском, тишина отдельным куском.
 * [toBook]: смещение в тексте задачи -> смещение в книге. Очередь у каждой сессии плеера своя: закрыта (seek, stop) -
 * put вернет false, задача остановится, ее слова в новую очередь не попадут. [delayFactor] - отладка: ждать долю
 * длины куска перед put (синтез медленнее). */
class PlayerSink(private val queue: AudioQueue, private val toBook: (Int) -> Int, private val delayFactor: Float = 0f, private val para: Int = -1) : Sink {
    private var written = 0L        // сэмплов задачи до текущего куска
    private val words = ArrayList<Triple<Int, Int, Int>>()
    @Volatile var failed = false; private set
    @Volatile var errorCode = 0; private set
    /** Начало в книге сегмента, который сейчас отдается или упал, -1 неизвестно. */
    var at = -1; private set
    /** Был ли звук речи и начало последнего сегмента с ним, -1 неизвестно. */
    var spoke = false; private set
    var sounded = -1; private set

    override fun segment(start: Int) { at = if (start < 0) -1 else toBook(start) }
    override fun start(sampleRate: Int): Boolean {
        if (sampleRate != queue.sampleRate) { failed = true; Log.e(SileroModels.TAG, "плеер: частота задачи $sampleRate, очереди ${queue.sampleRate}") }
        return !failed
    }
    override fun range(sample: Long, start: Int, end: Int) {
        words += Triple((sample - written).coerceAtLeast(0).toInt(), toBook(start), toBook(end))
    }
    override fun audio(pcm: ShortArray): Boolean {
        if (delayFactor > 0f) Thread.sleep((pcm.size * 1000L / queue.sampleRate * delayFactor).toLong())
        val r = words.toList(); words.clear()
        written += pcm.size
        val start = if (at >= 0) at else r.firstOrNull()?.second ?: -1
        spoke = true; if (start >= 0) sounded = start
        return queue.put(Chunk(pcm, true, r, start, para = para))
    }
    override fun silence(samples: Int): Boolean {
        written += samples
        return queue.put(Chunk(ShortArray(samples), false, emptyList(), -1, para = para))
    }
    override fun done() {}
    override fun error(code: Int) { failed = true; errorCode = code; Log.e(SileroModels.TAG, "плеер: задача синтеза, ошибка $code") }
}
