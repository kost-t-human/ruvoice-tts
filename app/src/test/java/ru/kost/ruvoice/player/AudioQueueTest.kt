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
        assertNotNull(q.take(100))
        assertTrue("take освободил место", done.await(1, TimeUnit.SECONDS))
        assertTrue(res.get())
        assertEquals(800, q.bufferedMs)
    }

    @Test fun clearUnblocksPut() {
        val q = AudioQueue(1000, sr)
        q.put(ms(800))
        val done = CountDownLatch(1)
        val res = AtomicReference<Boolean>()
        thread { res.set(q.put(ms(800))); done.countDown() }
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))
        q.clear()
        assertTrue(done.await(1, TimeUnit.SECONDS))
        assertEquals(false, res.get())
        assertEquals(0, q.bufferedMs)
    }

    @Test fun closeUnblocksAndRejects() {
        val q = AudioQueue(1000, sr)
        q.close()
        assertFalse(q.put(ms(10)))
        assertNull(q.take(10))
    }

    @Test fun takeTimeoutReturnsNull() {
        val q = AudioQueue(1000, sr)
        val t0 = System.nanoTime()
        assertNull(q.take(100))
        assertTrue((System.nanoTime() - t0) / 1_000_000 >= 90)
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
        small.take(10); small.put(ms(250)); assertTrue("порог не больше запаса", small.awaitReady(8000, Int.MAX_VALUE, 10))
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
        assertEquals(listOf(100, 107, -1, 120), List(4) { q.take(0)!!.sourceStart })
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
