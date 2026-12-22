package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class SleepTimerTest {
    private var t = 0L
    private val ev = mutableListOf<String>()
    private val timer = SleepTimer({ t }, object : SleepTimer.Listener {
        override fun onWarning() { ev += "w" }
        override fun onFire() { ev += "f" }
        override fun onReset() { ev += "r" }
    })
    private fun at(min: Int, sec: Int = 0) { t = (min * 60L + sec) * 1000; timer.tick() }

    @Test fun warnsOneMinuteBefore() {
        timer.start(15)
        at(13, 50); assertTrue(ev.isEmpty())
        at(14); at(14, 10); assertEquals(listOf("w"), ev)
        at(15); assertEquals(listOf("w", "f"), ev)
        at(16); assertEquals(listOf("w", "f"), ev)
    }

    @Test fun resetRestarts() {
        timer.start(15)
        t = 870_000; timer.reset()
        assertEquals(listOf("r"), ev)
        at(28); assertEquals(listOf("r"), ev)
        at(28, 30); assertEquals(listOf("r", "w"), ev)
    }

    @Test fun resetAfterWarningWarnsAgain() {
        timer.start(15); at(14)
        timer.reset(); at(28, 30)
        assertEquals(listOf("w", "r", "w"), ev)
    }

    @Test fun firesWithoutUi() {
        timer.start(15); at(15)
        assertEquals(listOf("f"), ev)
    }

    @Test fun zeroAndCancelAreOff() {
        timer.start(0); at(100); timer.reset()
        timer.start(15); timer.cancel(); at(100); timer.reset()
        assertTrue(ev.isEmpty())
        assertEquals(0L, timer.remainingMs)
    }

    @Test fun remaining() {
        timer.start(15); t = 60_000
        assertEquals(14 * 60_000L, timer.remainingMs)
    }

    @Test fun oneMinuteWarnsOnFirstTick() {
        timer.start(1); timer.tick()
        assertEquals(listOf("w"), ev)
    }

    @Test fun lateTickFiresWithoutWarning() {
        timer.start(15); at(16)
        assertEquals(listOf("f"), ev)
    }

    @Test fun extendAddsAndCancelsWarning() {
        timer.start(15); at(14, 30)
        timer.extend(10)
        assertEquals("30 с и еще 10 минут", 630_000L, timer.remainingMs)
        assertEquals(listOf("w", "r"), ev)
        at(24, 10); assertEquals(listOf("w", "r", "w"), ev)
        at(25); assertEquals(listOf("w", "r", "w", "f"), ev)
    }

    @Test fun resetNeverShortensExtended() {
        timer.start(15); timer.extend(10)
        t = 60_000; timer.reset()
        assertEquals(24 * 60_000L, timer.remainingMs)
        t = 20 * 60_000L; timer.reset()
        assertEquals(15 * 60_000L, timer.remainingMs)
    }

    @Test fun extendOffDoesNothing() {
        timer.extend(10); at(100)
        assertTrue(ev.isEmpty()); assertEquals(0L, timer.remainingMs)
    }

    /** Один тап по "+10": касание экрана сбрасывает, кнопка продлевает. Прибавляется к тому, что оставалось до тапа. */
    @Test fun tapOnPlusTenExtendsRemainder() {
        timer.start(30); at(29, 40)
        timer.reset(touch = true); t += 200; timer.extend(10)
        assertEquals(10 * 60_000L + 20_000 - 200, timer.remainingMs)
        t += 300; timer.reset(touch = true); t += 100; timer.extend(10)
        assertEquals("второй тап подряд", 20 * 60_000L + 20_000 - 600, timer.remainingMs)
        t += 60_000; timer.reset(touch = true); t += 5_000; timer.extend(10)
        assertEquals("касание было раньше и отдельно", 40 * 60_000L - 5_000, timer.remainingMs)
    }

    /** Движение (или команда) сбросило таймер, сразу за ним "+10": сброс был сам по себе, прибавляется к полному сроку. */
    @Test fun extendAfterMotionAddsToReset() {
        timer.start(30); at(29, 40)
        timer.reset(); t += 500; timer.extend(10)
        assertEquals(40 * 60_000L - 500, timer.remainingMs)
        timer.start(30); t += 29 * 60_000L + 40_000
        timer.reset(); t += 300; timer.reset(touch = true); t += 200; timer.extend(10)
        assertEquals("и касание той же кнопки после движения", 40 * 60_000L - 500, timer.remainingMs)
    }

    @Test fun lateExtendDoesNothing() {
        timer.start(1); at(1); timer.cancel(); timer.extend(10); at(20)
        assertEquals(0L, timer.remainingMs)
        assertEquals(listOf("f"), ev)
    }
}
