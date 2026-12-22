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

/** Очередь звука между синтезом и выводом: put ждет, пока в очереди больше [capacityMs]; кусок длиннее запаса
 * в пустую очередь входит. */
class AudioQueue(capacityMs: Int, val sampleRate: Int) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val items = ArrayDeque<Chunk>()
    private var samples = 0L
    private var waiting = 0     // put ждут места: очередь полна, даже если звука меньше запаса
    private var epoch = 0       // clear(): ждущие put возвращают false
    private var closed = false

    /** Сэмплов речи, поставленных за жизнь очереди (замер "накоплено 3000 мс"). */
    @Volatile var speechPut = 0L; private set

    @Volatile var capacityMs: Int = capacityMs
        set(v) { field = v; lock.withLock { changed.signalAll() } }

    val bufferedMs: Int get() = lock.withLock { (samples * 1000 / sampleRate).toInt() }

    fun isFull(): Boolean = lock.withLock { full() }
    private fun full() = waiting > 0 || samples * 1000 >= capacityMs.toLong() * sampleRate

    fun put(c: Chunk): Boolean = lock.withLock {
        val e = epoch
        while (!closed && e == epoch && samples > 0 && (samples + c.pcm.size) * 1000 > capacityMs.toLong() * sampleRate) {
            waiting++
            try { changed.await() } finally { waiting-- }
        }
        if (closed || e != epoch) return false
        items.addLast(c); samples += c.pcm.size
        if (c.speech) speechPut += c.pcm.size
        changed.signalAll()
        true
    }

    fun take(timeoutMs: Long): Chunk? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (items.isEmpty() && !closed && left > 0) left = changed.awaitNanos(left)
        items.removeFirstOrNull()?.also { samples -= it.pcm.size; changed.signalAll() }
    }

    /** Ждет готовности к выводу не дольше [timeoutMs]: в очереди конец абзаца или книги, [minSpeech] кусков речи,
     * [minMs] звука (не больше запаса) или очередь полна. */
    fun awaitReady(minMs: Int, minSpeech: Int, timeoutMs: Long): Boolean = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!closed) {
            if (items.isNotEmpty() && (items.any { it.paraEnd || it.last } || items.count { it.speech } >= minSpeech ||
                    samples * 1000 >= minOf(minMs, capacityMs).toLong() * sampleRate || full())) return true
            if (left <= 0) return false
            left = changed.awaitNanos(left)
        }
        false
    }

    fun clear() = lock.withLock { items.clear(); samples = 0; epoch++; changed.signalAll() }
    fun close() = lock.withLock { closed = true; items.clear(); samples = 0; changed.signalAll() }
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
