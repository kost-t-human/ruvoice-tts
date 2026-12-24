package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Гейт моделей: фраза экранного чтеца (urgent) входит раньше ждущей задачи книги (normal), идущую не прерывает. */
class PriorityGateTest {
    private val order: MutableList<String> = Collections.synchronizedList(ArrayList())

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!cond()) { check(System.nanoTime() < end) { "не дождались: $what" }; Thread.yield() }
    }

    private fun enter(g: PriorityGate, urgent: Boolean, name: String, inside: CountDownLatch? = null, leave: CountDownLatch? = null) =
        Thread { g.run(urgent) { order += name; inside?.countDown(); leave?.await(10, TimeUnit.SECONDS) } }.apply { start() }

    @Test fun normalAloneNotBlocked() {
        val g = PriorityGate()
        assertEquals(7, g.run(false) { 7 })
        assertEquals(0, g.waitingNormal)
    }

    @Test fun urgentGoesBeforeWaitingNormal() {
        val g = PriorityGate()
        val aIn = CountDownLatch(1); val aOut = CountDownLatch(1)
        val a = enter(g, false, "A", aIn, aOut)
        assertTrue(aIn.await(10, TimeUnit.SECONDS))
        val b = enter(g, false, "B")
        until("B ждет") { g.waitingNormal == 1 }
        val c = enter(g, true, "C")
        until("C ждет") { g.waitingUrgent == 1 }
        aOut.countDown()
        for (t in listOf(a, b, c)) t.join(10_000)
        assertEquals(listOf("A", "C", "B"), order.toList())
    }

    @Test fun urgentDoesNotPreemptRunning() {
        val g = PriorityGate()
        val aIn = CountDownLatch(1); val aOut = CountDownLatch(1)
        val a = enter(g, false, "A", aIn, aOut)
        assertTrue(aIn.await(10, TimeUnit.SECONDS))
        val c = enter(g, true, "C")
        until("C ждет") { g.waitingUrgent == 1 }
        assertEquals(listOf("A"), order.toList())
        aOut.countDown()
        a.join(10_000); c.join(10_000)
        assertEquals(listOf("A", "C"), order.toList())
    }

    /** Пул остановили (shutdownNow) посреди ожидания: ждущий normal выходит без следа, гейт не остается занятым. */
    @Test fun interruptedNormalLeavesGateFree() {
        val g = PriorityGate()
        g.urgentBegin()
        var thrown: Throwable? = null
        val b = Thread { try { g.run(false) { order += "B" } } catch (e: InterruptedException) { thrown = e } }.apply { start() }
        until("B ждет") { g.waitingNormal == 1 }
        b.interrupt(); b.join(10_000)
        assertTrue(thrown is InterruptedException)
        assertEquals(0, g.waitingNormal)
        g.urgentEnd()
        assertEquals(3, g.run(false) { 3 })
        assertEquals(emptyList<String>(), order.toList())
    }

    /** Тишина после чтеца считается и тогда, когда моделей он не трогал. */
    @Test fun spokenAfterUrgentEnd() {
        val g = PriorityGate()
        assertFalse("еще не говорил", g.spoken(60_000))
        g.urgentBegin(); assertTrue("говорит", g.spoken(0))
        g.urgentEnd(); assertTrue("только что замолчал", g.spoken(60_000)); assertFalse("давно", g.spoken(0))
    }

    @Test fun urgentBeginBlocksNewNormal() {
        val g = PriorityGate()
        g.urgentBegin()
        val b = enter(g, false, "B")
        until("B ждет") { g.waitingNormal == 1 }
        assertFalse(order.contains("B"))
        // сам чтец входит, пока его urgentBegin выставлен
        assertEquals(1, g.run(true) { 1 })
        g.urgentEnd()
        b.join(10_000)
        assertEquals(listOf("B"), order.toList())
        assertEquals(0, g.waitingNormal)
    }
}
