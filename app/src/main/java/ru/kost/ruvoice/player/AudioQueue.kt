package ru.kost.ruvoice.player

import android.util.Log
import ru.kost.ruvoice.Aloud
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Sink
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Кусок звука плеера. [ranges]: (сэмпл в куске, начало, конец слова в книге). [sourceStart]: начало куска в книге, есть и
 * без слов (число: подсветки нет, а место известно), -1 у тишины. [paraEnd]: пауза после абзаца, [last]: конец книги
 * (пустой кусок), с [error] - обрыв: звук до него доигрывается. [skip]: пустой кусок на месте предложения, которое не вышло
 * прочитать. [para]: начало абзаца в книге; -1 не из книги. [part]: продолжение куска, отданного
 * частями. [say]: вместо звука здесь скажет сам движок, [pcm] - пустое место примерной длины. */
class Chunk(val pcm: ShortArray, val speech: Boolean, val ranges: List<Triple<Int, Int, Int>>, val sourceStart: Int,
            val paraEnd: Boolean = false, val last: Boolean = false, val para: Int = -1, val skip: Boolean = false, val error: Throwable? = null, val part: Boolean = false, val say: Aloud? = null)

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
    private var writer: Any? = null   // чьи куски берем: [swapTail] отдает ленту другому синтезу
    @Volatile var closed = false; private set

    /** Сэмплов речи, поставленных за жизнь очереди (замер "накоплено 3000 мс"). */
    @Volatile var speechPut = 0L; private set
    private var put = 0L        // поставлено после начала чтения или последнего seek
    /** Чтение только началось или место сменили, а впереди мало: человек ждет звука или вот вот пойдет дальше. Дальше по книге - нет,
     * даже если синтез не успевает: иначе он резал бы каждое предложение. */
    val hurry: Boolean get() = lock.withLock { samples < HURRY_MS / 1000 * sampleRate && put < FRESH_MS / 1000 * sampleRate }

    @Volatile var capacityMs: Int = capacityMs
        set(v) { field = v; lock.withLock { changed.signalAll() } }

    val bufferedMs: Int get() = lock.withLock { (samples * 1000 / sampleRate).toInt() }

    fun isFull(): Boolean = lock.withLock { full() }
    private fun full() = waiting > 0 || samples * 1000 >= capacityMs.toLong() * sampleRate

    /** [by] - синтез, который кладет: после [swapTail] прежнему false. */
    fun put(c: Chunk, by: Any? = null): Boolean = lock.withLock {
        fun mine() = !closed && (by == null || writer == null || writer === by)
        while (mine() && samples > 0 && (samples + c.pcm.size) * 1000 > capacityMs.toLong() * sampleRate) {
            waiting++
            try { changed.await() } finally { waiting-- }
        }
        if (!mine()) return false
        items.addLast(c); samples += c.pcm.size; put += c.pcm.size
        if (c.speech) speechPut += c.pcm.size
        changed.signalAll()
        true
    }

    /** Кусок с места чтения; null - впереди пусто, ждать через [awaitReady]. [cut] - сэмпл, на котором его разделить: взята будет
     * первая часть; 0 - целиком. */
    fun take(cut: (Chunk) -> Int = { 0 }): Chunk? = lock.withLock {
        val at = items.getOrNull(pos)?.let { c -> cut(c).takeIf { it in 1 until c.pcm.size } }
        if (at != null) { val (a, b) = Tape.split(items[pos], at, sampleRate); items[pos] = a; items.add(pos + 1, b) }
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
        floor = pos; put = 0
        behind = items.subList(0, pos).sumOf { it.pcm.size.toLong() }; samples = items.sumOf { it.pcm.size.toLong() } - behind
        trim(); changed.signalAll()
        true
    }

    /** Меняет хвост ленты: [find] (куски, место чтения) говорит, с какого куска держать сыгранное (раньше оно тоже устарело), с
     * какого места выбросить готовое и от кого брать куски дальше. Null - все как было, false. */
    fun swapTail(find: (List<Chunk>, Int) -> Triple<Int, Spot, Any>?): Boolean = lock.withLock {
        val (from, s, by) = find(items, pos) ?: return false
        if (closed) return false
        if (s.at > 0) { val (a, b) = Tape.split(items[s.i], minOf(s.at, items[s.i].pcm.size), sampleRate); items[s.i] = a; items.add(s.i + 1, b) }
        val end = if (s.at > 0) s.i + 1 else s.i
        while (items.size > end) items.removeLast()
        repeat(from) { items.removeFirst() }
        pos -= from; floor = maxOf(0, floor - from); writer = by
        behind = items.subList(0, pos).sumOf { it.pcm.size.toLong() }; samples = items.sumOf { it.pcm.size.toLong() } - behind
        changed.signalAll()
        true
    }

    /** Ждет готовности к выводу не дольше [timeoutMs]: впереди конец абзаца или книги, [minSpeech] кусков речи (части одного - за один),
     * [minMs] звука (не больше запаса) или очередь полна. */
    fun awaitReady(minMs: Int, minSpeech: Int, timeoutMs: Long): Boolean = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!closed) {
            val ahead = items.subList(pos, items.size)
            if (ahead.isNotEmpty() && (ahead.any { it.paraEnd || it.last } || ahead.count { it.speech && !it.part } >= minSpeech ||
                    samples * 1000 >= minOf(minMs, capacityMs).toLong() * sampleRate || full())) return true
            if (left <= 0) return false
            left = changed.awaitNanos(left)
        }
        false
    }

    fun close() = lock.withLock { closed = true; items.clear(); pos = 0; floor = 0; samples = 0; behind = 0; changed.signalAll() }

    private companion object { const val HURRY_MS = 10_000L; const val FRESH_MS = 30_000L }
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

    /** Первое, что звучит после сноски с меткой [note]. Слова сноски начинаются на метке и книги не захватывают, кроме знака
     * сразу за меткой ("[1]."): он приклеен к последнему. То, что начинается на метке, а кончается в слове книги, - склейка с
     * ним или число сноски, границы не видно. */
    fun afterNote(items: List<Chunk>, note: Int, bare: (Int, Int) -> Boolean): Spot? {
        fun mine(w: Triple<Int, Int, Int>) = w.second == note && bare(note, w.third)
        fun beyond(at: Int) = at > note && bare(note, at)
        val i = items.indexOfLast { it.ranges.any(::mine) }
        if (i < 0) return null
        items[i].ranges.let { it.getOrNull(it.indexOfLast(::mine) + 1) }?.let { w -> return Spot(i, w.first).takeIf { beyond(w.second) } }
        val k = (i + 1 until items.size).firstOrNull { items[it].sourceStart >= 0 } ?: return null
        return Spot(k).takeIf { !items[k].skip && beyond(items[k].sourceStart) }
    }

    /** Кусок речи надвое по сэмплу [at]; стык сведен к нулю с обеих сторон. */
    fun split(c: Chunk, at: Int, sampleRate: Int): Pair<Chunk, Chunk> {
        val a = c.pcm.copyOfRange(0, at); val b = c.pcm.copyOfRange(at, c.pcm.size)
        val n = minOf(sampleRate * FADE_MS / 1000, a.size, b.size)
        for (k in 0 until n) { b[k] = (b[k] * k / n).toShort(); a[a.size - 1 - k] = (a[a.size - 1 - k] * k / n).toShort() }
        val (x, y) = c.ranges.partition { it.first < at }; val said = c.say?.split(at, c.pcm.size)
        return Chunk(a, c.speech, x, c.sourceStart, para = c.para, say = said?.first) to
            Chunk(b, c.speech, y.map { (t, s, e) -> Triple(t - at, s, e) }, y.firstOrNull()?.second ?: -1, para = c.para, say = said?.second)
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
class PlayerSink(private val queue: AudioQueue, private val toBook: (Int) -> Int, private val delayFactor: Float = 0f, private val para: Int = -1,
                 private val by: Any? = null, private val live: Boolean = false, override val tempo: Float = 1f) : Sink {
    private var written = 0L        // сэмплов задачи до текущего куска
    private val words = ArrayList<Triple<Int, Int, Int>>()
    @Volatile var failed = false; private set
    @Volatile var errorCode = 0; private set
    /** Начало в книге сегмента, который сейчас отдается или упал, -1 неизвестно. */
    var at = -1; private set
    /** Был ли звук речи и начало последнего сегмента с ним, -1 неизвестно. */
    var spoke = false; private set
    var sounded = -1; private set

    override val hurry get() = live && queue.hurry
    override val aheadMs get() = if (live) (queue.bufferedMs / tempo).toInt() else Int.MAX_VALUE
    override val apart get() = true
    private var part = false
    override fun segment(start: Int) { at = if (start < 0) -1 else toBook(start); part = false }
    override fun start(sampleRate: Int): Boolean {
        if (sampleRate != queue.sampleRate) { failed = true; Log.e(SileroModels.TAG, "плеер: частота задачи $sampleRate, очереди ${queue.sampleRate}") }
        return !failed
    }
    /** Чего в книге не отмечать: [BookSynth] узнаёт здесь знак сразу за меткой сноски. */
    var skip: (Int, Int) -> Boolean = { _, _ -> false }
    override fun range(sample: Long, start: Int, end: Int) {
        if (skip(start, end)) return
        words += Triple((sample - written).coerceAtLeast(0).toInt(), toBook(start), toBook(end))
    }
    override fun aloud(say: Aloud, samples: Int): Boolean = put(ShortArray(samples), say)
    override fun audio(pcm: ShortArray): Boolean = put(pcm, null)
    private fun put(pcm: ShortArray, say: Aloud?): Boolean {
        if (delayFactor > 0f) Thread.sleep((pcm.size * 1000L / queue.sampleRate * delayFactor).toLong())
        val r = words.toList(); words.clear()
        written += pcm.size
        val start = if (at >= 0 && !part) at else r.firstOrNull()?.second ?: -1
        spoke = true; if (start >= 0) sounded = start
        return queue.put(Chunk(pcm, true, r, start, para = para, part = part, say = say), by).also { part = true }
    }
    override fun silence(samples: Int): Boolean {
        written += samples
        return queue.put(Chunk(ShortArray(samples), false, emptyList(), -1, para = para), by)
    }
    override fun done() {}
    override fun error(code: Int) { failed = true; errorCode = code; Log.e(SileroModels.TAG, "плеер: задача синтеза, ошибка $code") }
}
