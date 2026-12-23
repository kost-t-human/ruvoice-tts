package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class AudioQueueTest {
    private val sr = 48000
    private fun ms(n: Int, speech: Boolean = true) = Chunk(ShortArray(sr * n / 1000), speech, emptyList(), 0)

    @Test fun putBlocksWhenFull() {
        val q = AudioQueue(1000, sr)
        assertTrue(q.put(ms(800)))
        val done = CountDownLatch(1)
        val res = AtomicReference<Boolean>()
        thread { res.set(q.put(ms(800))); done.countDown() }
        assertFalse("второй кусок не влез, put ждет", done.await(300, TimeUnit.MILLISECONDS))
        assertTrue(q.isFull())
        assertNotNull(q.take())
        assertTrue("take освободил место", done.await(1, TimeUnit.SECONDS))
        assertTrue(res.get())
        assertEquals(800, q.bufferedMs)
    }

    /** Торопимся, пока впереди мало и чтение недавно началось; синтез, который не успевает всегда, - не повод. */
    @Test fun hurriesOnlyAfterStart() {
        val q = AudioQueue(45_000, sr, 60_000)
        assertTrue(q.hurry)
        q.put(ms(9000)); assertTrue(q.hurry)
        q.put(ms(2000)); assertFalse("запас есть", q.hurry)
        q.take(); assertTrue(q.hurry)
        q.put(ms(20_000)); q.take(); q.take(); assertEquals(0, q.bufferedMs); assertFalse("читаем давно", q.hurry)
        q.seek { l, _, _ -> Spot(l.lastIndex) }; q.take(); assertTrue("место сменили", q.hurry)
    }

    @Test fun closeUnblocksAndRejects() {
        val q = AudioQueue(1000, sr)
        q.close()
        assertFalse(q.put(ms(10)))
        assertNull(q.take())
    }

    /** Взята только первая часть куска, вторая ждет на своем месте со своими словами; за краем куска не делится. */
    @Test fun takeCutsChunk() {
        val q = AudioQueue(1000, sr)
        q.put(Chunk(ShortArray(1000), true, listOf(Triple(0, 0, 4), Triple(600, 10, 14)), 0)); q.put(ms(10))
        val was = q.bufferedMs
        val a = q.take { 600 }!!
        assertEquals(600, a.pcm.size); assertEquals(listOf(Triple(0, 0, 4)), a.ranges); assertTrue(q.bufferedMs < was)
        val b = q.take { 400 }!!
        assertEquals(400, b.pcm.size); assertEquals(10, b.sourceStart); assertEquals(listOf(Triple(0, 10, 14)), b.ranges)
        assertEquals(480, q.take()!!.pcm.size); assertNull(q.take { 5 }); assertEquals(0, q.bufferedMs)
    }

    @Test fun capacityChangeWakesPut() {
        val q = AudioQueue(1000, sr)
        q.put(ms(800))
        val done = CountDownLatch(1)
        thread { q.put(ms(800)); done.countDown() }
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))
        q.capacityMs = 2000
        assertTrue(done.await(1, TimeUnit.SECONDS))
    }

    /** Старт: два куска речи, или minMs звука, или конец абзаца, или полная очередь. Пустая очередь не готова никогда. */
    @Test fun readiness() {
        val q = AudioQueue(45000, sr)
        assertFalse(q.awaitReady(3000, 2, 10))
        q.put(ms(500)); assertFalse(q.awaitReady(3000, 2, 10))
        q.put(ms(200, speech = false)); assertFalse("тишина не кусок речи", q.awaitReady(3000, 2, 10))
        q.put(ms(500)); assertTrue(q.awaitReady(3000, 2, 10))
        val u = AudioQueue(45000, sr)
        u.put(ms(2000)); u.put(ms(2000)); assertFalse("underrun ждет 8 с", u.awaitReady(8000, Int.MAX_VALUE, 10))
        u.put(Chunk(ShortArray(100), false, emptyList(), -1, paraEnd = true)); assertTrue("конец абзаца", u.awaitReady(8000, Int.MAX_VALUE, 10))
        val small = AudioQueue(200, sr)
        small.put(ms(150)); assertFalse(small.awaitReady(8000, Int.MAX_VALUE, 10))
        small.take(); small.put(ms(250)); assertTrue("порог не больше запаса", small.awaitReady(8000, Int.MAX_VALUE, 10))
        // сыгранное и готовность не касаются друг друга
        val t = AudioQueue(45000, sr, 60_000)
        repeat(3) { t.put(ms(2000)) }; repeat(3) { t.take() }
        assertFalse("впереди пусто", t.awaitReady(0, 0, 10))
        t.put(ms(100)); assertTrue(t.awaitReady(0, 0, 10)); assertFalse("сыгранные куски не в счет", t.awaitReady(3000, 2, 10))
    }

    private fun tape(q: AudioQueue) = ArrayList<Chunk>().also { all -> q.seek { items, _, _ -> all += items; null } }

    /** Назад и вперед по ленте: те же куски, запас считается от места чтения. */
    @Test fun seekMovesReadingPlace() {
        val q = AudioQueue(10_000, sr, 60_000)
        val c = List(4) { ms(1000) }; c.forEach { q.put(it) }
        assertSame(c[0], q.take()); assertSame(c[1], q.take()); assertEquals(2000, q.bufferedMs)
        assertTrue(q.seek { _, _, pos -> assertEquals(2, pos); Spot(0) })
        assertEquals(4000, q.bufferedMs); assertSame(c[0], q.take())
        assertTrue(q.seek { _, _, _ -> Spot(3) }); assertEquals(1000, q.bufferedMs)
        q.seek { _, floor, pos -> assertEquals("чтение подряд началось здесь", 3 to 3, floor to pos); null }
        assertSame(c[3], q.take())
        assertTrue("в конец ленты", q.seek { items, _, _ -> Spot(items.size) }); assertNull(q.take())
        assertFalse("места нет - ничего не меняется", q.seek { _, _, _ -> null }); assertEquals(0, q.bufferedMs)
    }

    /** Сыгранного хранится не больше предела, готовое впереди не теряется. */
    @Test fun keepsLimitedPast() {
        val q = AudioQueue(60_000, sr, 3000)
        val c = List(8) { ms(1000) }; c.forEach { q.put(it) }
        repeat(6) { q.take() }
        assertEquals("три секунды позади и две впереди", c.drop(3), tape(q))
        q.seek { _, _, _ -> Spot(0) }; assertEquals(5000, q.bufferedMs); assertSame(c[3], q.take())
        q.seek { items, _, _ -> Spot(items.size) }
        assertEquals("прыжок вперед тоже оставляет не больше предела", c.drop(5), tape(q))
        val long = AudioQueue(60_000, sr, 500); repeat(2) { long.put(ms(1000)); long.take() }
        assertEquals("взятый последним остается, даже если он длиннее предела", 1, tape(long).size)
    }

    /** Ждущий put: переход назад места ему не дает, переход вперед дает сразу. */
    @Test fun seekAndWaitingPut() {
        val q = AudioQueue(2000, sr, 60_000)
        q.put(ms(1000)); q.take(); q.put(ms(1000)); q.put(ms(1000))
        val done = CountDownLatch(1); val late = ms(1000)
        thread { q.put(late); done.countDown() }
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))
        q.seek { _, _, _ -> Spot(0) }
        assertFalse("назад: впереди стало больше", done.await(200, TimeUnit.MILLISECONDS))
        q.seek { items, _, _ -> Spot(items.size) }
        assertTrue("вперед: место есть", done.await(1, TimeUnit.SECONDS))
        assertSame("и звучит ровно он", late, q.take())
    }

    @Test fun closeUnblocksPutAndForgets() {
        val q = AudioQueue(1000, sr, 60_000)
        q.put(ms(800))
        val done = CountDownLatch(1); val res = AtomicReference<Boolean>()
        thread { res.set(q.put(ms(800))); done.countDown() }
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))
        q.close()
        assertTrue(done.await(1, TimeUnit.SECONDS)); assertEquals(false, res.get())
        assertFalse("после закрытия перейти некуда", q.seek { _, _, _ -> Spot(0) }); assertEquals(0, q.bufferedMs)
    }

    /** Цель посреди куска: он делится на два по сэмплу, края сведены, слова разошлись по своим частям. */
    @Test fun seekInsideChunkSplitsIt() {
        val q = AudioQueue(60_000, sr, 60_000)
        val at = sr / 2
        q.put(Chunk(ShortArray(sr) { 1000 }, true, listOf(Triple(10, 0, 3), Triple(at, 5, 9), Triple(at + 100, 10, 12)), 0, para = 0))
        q.take()
        assertTrue(q.seek { _, _, _ -> Spot(0, at) })
        val c = q.take()!!
        assertEquals(sr - at, c.pcm.size); assertEquals(listOf(Triple(0, 5, 9), Triple(100, 10, 12)), c.ranges); assertEquals(5, c.sourceStart)
        assertEquals("без щелчка", 0, c.pcm[0].toInt()); assertEquals(1000, c.pcm[sr / 100].toInt())
        val (a, b) = tape(q); assertSame(c, b)
        assertEquals(at, a.pcm.size); assertEquals(listOf(Triple(10, 0, 3)), a.ranges); assertEquals(0, a.sourceStart); assertEquals(0, a.pcm.last().toInt())
    }

    /** Хвост ленты считает заново другой синтез: прежний, даже ждавший места, ничего больше не положит. */
    @Test fun swapTailChangesWriter() {
        val q = AudioQueue(1000, sr, 60_000); val old = Any(); val new = Any()
        fun at(n: Int, s: Int) = Chunk(ShortArray(sr * n / 1000), true, listOf(Triple(0, s, s + 1), Triple(sr / 10, s + 5, s + 6)), s)
        for (s in listOf(0, 10, 20)) assertTrue(q.put(at(300, s), old))
        q.take(); q.take()
        val res = AtomicReference<Boolean>(); val done = CountDownLatch(1)
        thread { res.set(q.put(at(900, 30), old)); done.countDown() }
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))
        assertFalse("не время", q.swapTail { _, _ -> null })
        assertTrue(q.swapTail { items, pos -> assertEquals(3, items.size); assertEquals(2, pos); Triple(1, Spot(2, sr / 10), new) })
        assertTrue(done.await(1, TimeUnit.SECONDS)); assertFalse("прежний отстал", res.get())
        assertEquals("начало куска осталось", 100, q.bufferedMs)
        assertTrue(q.put(at(200, 25), new)); assertEquals(300, q.bufferedMs)
        assertEquals(20, q.take()!!.sourceStart); assertEquals(25, q.take()!!.sourceStart); assertNull(q.take())
        assertTrue(q.seek { items, floor, _ -> assertEquals(listOf(10, 20, 25), items.map { it.sourceStart }); assertEquals(0, floor); Spot(0) })
    }
}

/** Поиск места на ленте по тексту книги. */
class TapeTest {
    private fun c(at: Int, vararg words: Pair<Int, Int>, skip: Boolean = false) =
        Chunk(ShortArray(if (skip) 0 else 1000), !skip, words.mapIndexed { i, (s, e) -> Triple(i * 100, s, e) }, at, skip = skip)
    private val quiet = Chunk(ShortArray(500), false, emptyList(), -1)
    private fun bare(text: String) = { a: Int, b: Int -> text.substring(a, b).none(Char::isLetterOrDigit) }
    private fun spot(s: Spot?) = s?.let { it.i to it.at }

    @Test fun sentenceFound() {
        val text = "Он встал. — Ветер стих. Да. 12 лет. Ушел"
        val wind = text.indexOf("—"); val yes = text.indexOf("Да"); val n = text.indexOf("12"); val gone = text.indexOf("Ушел")
        val w = text.indexOf("Ветер"); val y = text.indexOf("лет")
        val items = listOf(c(0, 0 to 2, 3 to 8), quiet, c(w, w to w + 5, w + 6 to w + 10, yes to yes + 2), quiet, c(n, y to y + 3), c(gone, gone to gone + 4))
        fun at(s: Int) = spot(Tape.sentence(items, s, bare(text)))
        assertEquals(0 to 0, at(0))
        assertEquals("тире перед первым словом", 2 to 0, at(wind))
        assertEquals("предложение внутри куска", 2 to 200, at(yes))
        assertEquals("кусок с числа", 4 to 0, at(n))
        assertEquals(5 to 0, at(gone))
        assertNull("еще не посчитано", at(text.length))
    }

    /** Начало не определить: число в середине куска, начало уже забыто, предложение пропущено. */
    @Test fun sentenceUnknown() {
        val text = "Он встал. 12 лет прошло. Да."
        val n = text.indexOf("12"); val y = text.indexOf("лет"); val yes = text.indexOf("Да")
        assertNull("число внутри куска", Tape.sentence(listOf(c(0, 0 to 2, 3 to 8, y to y + 3)), n, bare(text)))
        assertNull("лента начинается с середины", Tape.sentence(listOf(c(y, y to y + 3), c(yes, yes to yes + 2)), n, bare(text)))
        val skipped = listOf(c(0, 0 to 2), c(n, skip = true), c(yes, yes to yes + 2))
        assertNull("пропущенное", Tape.sentence(skipped, n, bare(text)))
        assertNull("пропущено после начала", Tape.sentence(listOf(c(n, y to y + 3), c(n, skip = true)), n, bare(text)))
        assertEquals("остальное на ленте годится", 2 to 0, spot(Tape.sentence(skipped, yes, bare(text))))
    }

    /** За сноской: ее слова стоят на метке, конец сноски - последнее из них. */
    @Test fun placeAfterNote() {
        val text = "Он встал и ушел. 5 дней."
        val m = 8; val next = text.indexOf("и")
        val note = c(m, m to m, m to m); val rest = c(next, next to next + 1)
        fun at(vararg items: Chunk) = spot(Tape.afterNote(items.toList(), m, bare(text)))
        assertEquals("своим куском", 3 to 0, at(c(0, 0 to 2, 3 to 8), note, quiet, rest))
        assertEquals("тем же куском", 1 to 200, at(note, c(m, m to m, m to m, next to next + 1)))
        assertNull("текст за сноской не посчитан", at(c(0, 0 to 2, 3 to 8), note, quiet))
        assertNull("дальше еще число сноски", at(note, c(m)))
        assertNull("сноски на ленте нет", at(c(0, 0 to 2, 3 to 8), rest))
    }

    /** Знак книги за меткой приклеен к последнему слову сноски: ее конец все равно за ним. Приклеено слово - границы не видно. */
    @Test fun signGluedToNoteEnd() {
        for (sign in listOf(".", ",", "»", "...", ")", "»,")) {
            val text = "Он встал$sign Потом ушел."
            val m = 8; val next = text.indexOf("Потом")
            fun at(vararg items: Chunk) = spot(Tape.afterNote(items.toList(), m, bare(text)))
            val end = m to m + sign.length
            assertEquals("«$sign» своим куском", 1 to 0, at(c(m, m to m, end), c(next, next to next + 5)))
            assertEquals("«$sign» тем же куском", 0 to 200, at(c(m, m to m, end, next to next + 5)))
        }
        val text = "Он встал-таки. Потом ушел."; val m = 8; val next = text.indexOf("Потом")
        assertNull(Tape.afterNote(listOf(c(m, m to m, m to 13, next to next + 5)), m, bare(text)))
        assertNull(Tape.afterNote(listOf(c(m, m to m), c(m, m to 13)), m, bare(text)))
    }
}

class PlayerSinkTest {
    /** Место куска - начало сегмента в книге, есть слова или нет; не нашлось - первое слово. */
    @Test fun chunkKnowsItsPlace() {
        val q = AudioQueue(60_000, 24000)
        val s = PlayerSink(q, { it + 100 }, para = 100)
        s.segment(0); s.range(5, 2, 4); s.audio(ShortArray(10))
        s.segment(7); s.audio(ShortArray(10))
        s.silence(5)
        s.segment(-1); s.range(25, 20, 22); s.audio(ShortArray(10))
        assertEquals(listOf(100, 107, -1, 120), List(4) { q.take()!!.sourceStart })
        assertTrue(s.spoke); assertEquals(120, s.sounded)
        s.segment(30); assertEquals("упавший сегмент", 130, s.at)
    }
}

class SpeechLoopIdleTest {
    private val min = 60_000L

    /** Таймер простоя плеера не выгружает модель, которой пользовались недавно (проба правки, другая книга). */
    @Test fun idleUnloadWaitsForRecentUse() {
        val now = 100 * min
        assertEquals("звучало минуту назад: ждать остаток", 4 * min, SpeechLoop.unloadDelay(now, now - min, 5 * min))
        assertEquals("простой вышел: выгружать", 0L, SpeechLoop.unloadDelay(now, now - 6 * min, 5 * min))
    }
}

class ChunkTimingTest {
    @Test fun scaleRanges() {
        val r = listOf(Triple(0, 1, 2), Triple(4800, 3, 4), Triple(9600, 5, 6))
        assertEquals(listOf(Triple(0, 1, 2), Triple(1600, 3, 4), Triple(3200, 5, 6)), ChunkTiming.scaleRanges(r, 9600, 3200))
        assertSame(r, ChunkTiming.scaleRanges(r, 9600, 9600))
    }
}
