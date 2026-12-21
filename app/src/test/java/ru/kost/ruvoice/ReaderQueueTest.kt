package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Порядок событий очереди читалок: speak идёт в binder-потоке, onSynthesizeText — в своём, и на простаивающем движке
 * запрос начинается раньше, чем speak вернулся. */
class ReaderQueueTest {
    private val q = ReaderQueue()
    private fun next(uid: Int = 1) = q.next(uid)?.text?.toString()

    /** Как onTransact обёртки: [transact] — то, что происходит внутри speak фреймворка; false — отказ. */
    private fun speak(text: String, uid: Int = 1, flush: Boolean = false, transact: () -> Boolean = { true }) {
        val item = q.enqueue(uid, text, flush)
        q.settled(item, transact())
    }

    /** Движок простаивает: запрос A успел начаться, пока его speak ещё не вернулся. Следующий у A — B, а не сам A. */
    @Test fun startedBeforeSpeakReturned() {
        val inTransact = CountDownLatch(1); val started = CountDownLatch(1)
        val engine = Thread { inTransact.await(); q.take(1, "A"); started.countDown() }.apply { start() }
        speak("A") { inTransact.countDown(); assertTrue("замок занят на время speak", started.await(10, TimeUnit.SECONDS)); true }
        engine.join()
        assertNull("запрос остался в очереди и заготовит сам себя", next())
        speak("B")
        assertEquals("B", next())
    }

    /** Обычный порядок и одинаковые реплики подряд: снимается одна. */
    @Test fun repeatedTextTakenOnce() {
        speak("Да."); speak("Да."); speak("B")
        q.take(1, "Да."); assertEquals("Да.", next())
        q.take(1, "Да."); assertEquals("B", next())
    }

    /** QUEUE_FLUSH: speak внутри себя останавливает текущий запрос (onStop), новый кусок при этом остаётся. */
    @Test fun flushKeepsItsOwnChunk() {
        speak("старый"); q.take(1, "старый"); speak("ждал")
        speak("новый", flush = true) { synchronized(q.queued) { q.forgetApp(1) }; true }
        assertEquals("новый", next())
        synchronized(q.queued) { q.forgetApp(1) }   // просто stop()
        assertNull(next())
    }

    /** Чтец сказал тот же текст, что стоит у читалки: кусок читалки остаётся. */
    @Test fun otherAppWithSameTextKeepsChunk() {
        speak("Глава 1"); speak("Глава 1", uid = 2, flush = true)
        q.take(2, "Глава 1")
        assertEquals("Глава 1", next()); assertNull(next(2))
    }

    @Test fun refusedSpeakIsForgotten() {
        speak("A") { false }
        assertNull(next())
        val item = q.enqueue(1, "B", false); q.take(1, "B"); q.settled(item, false)   // отказ после старта: снимать нечего
        assertNull(next())
    }

    /** Кусок пришёл, когда запрос уже поставил все свои сегменты: заготовку зовёт speak, один раз и только своей читалке. */
    @Test fun lateChunkCallsPrefetcher() {
        var calls = 0
        q.prefetcher = 1 to { calls++; assertEquals("B", next()) }
        speak("чужой", uid = 2); assertEquals(0, calls)
        speak("B"); assertEquals(1, calls)
        speak("C") { false }; assertEquals(1, calls)
    }
}
