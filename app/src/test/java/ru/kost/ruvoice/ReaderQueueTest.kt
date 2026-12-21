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

    /** stop() из другого потока, пока speak той же читалки не вернулся: кусок сброшен, а не ждёт следующего запроса. */
    @Test fun stopDuringSpeakDropsChunk() {
        speak("A") { Thread { synchronized(q.queued) { q.forgetApp(1) } }.apply { start(); join() }; true }
        assertNull(next())
    }

    /** B ещё не принят, а C уже стоит за ним: заготовку не берёт никто. Фреймворк B отверг — готовится C. */
    @Test fun refusedChunkIsNotPrefetched() {
        val prepared = ArrayList<String>()
        q.prefetcher = 1 to { next()?.let { prepared += it } }
        val inTransact = CountDownLatch(1); val refuse = CountDownLatch(1)
        val b = Thread { speak("B") { inTransact.countDown(); refuse.await(10, TimeUnit.SECONDS); false } }.apply { start() }
        assertTrue(inTransact.await(10, TimeUnit.SECONDS))
        q.prefetcher!!.second()   // текущий запрос поставил последний свой сегмент
        speak("C")
        assertEquals("готовится непринятый кусок", emptyList<String>(), prepared)
        refuse.countDown(); b.join()
        assertEquals(listOf("C"), prepared)
    }

    /** Кусок заготовлен со словарём пользователя («за+мок»); тот же текст просят без словаря (ruvoice.nodict), при сборе имён или
     * из другого приложения — готовый звук не годится. */
    @Test fun prefetchOnlyForSameRequest() {
        fun key(noDict: Boolean = false, audit: Boolean = false) = SynthJob.prefetchKey(noDict, audit, "словарь: замок=за+мок", "Старый замок.")
        fun put() = ReaderQueue.Prefetch(1, key()!!, emptyList()).also { q.prefetch = it }
        for ((why, uid, k) in listOf(Triple("без словаря", 1, key(noDict = true)), Triple("сбор имён", 1, key(audit = true)), Triple("чужое приложение", 2, key()))) {
            val p = put()
            assertNull(why, q.takePrefetch(uid, k))
            assertTrue(why, p.dead); assertNull(why, q.prefetch)
        }
        val p = put()
        assertSame(p, q.takePrefetch(1, key())); assertFalse(p.dead); assertNull(q.prefetch)
    }

    /** Первое число ответа speak: 0 — дальше результат, -127 и -128 — служебный заголовок перед ним (Parcel.writeNoException). */
    @Test fun replyHeaders() {
        assertTrue(ReaderQueue.accepted(0) { 0 }); assertFalse(ReaderQueue.accepted(0) { -1 })
        for (h in listOf(-127, -128)) assertTrue("$h", ReaderQueue.accepted(h) { fail("за заголовком не результат"); 0 })
        assertFalse("исключение", ReaderQueue.accepted(-1) { 0 })
    }

    /** Кусок пришёл, когда запрос уже поставил все свои сегменты: заготовку зовёт speak, один раз и только своей читалке. */
    @Test fun lateChunkCallsPrefetcher() {
        var calls = 0
        q.prefetcher = 1 to { calls++; assertEquals("B", next()) }
        speak("чужой", uid = 2); assertEquals(0, calls)
        speak("B"); assertEquals(1, calls)
    }
}
