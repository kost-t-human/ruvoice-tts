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

    /** Свой срок предупреждения: тик зовут ровно к нему, а короткому таймеру он урезан до половины. */
    @Test fun warnsWhenAsked() {
        fun timer(sec: Int) = SleepTimer({ t }, timer.listener) { sec * 1000L }
        timer(15).run {
            assertEquals("не заведен", Long.MAX_VALUE, nextMs)
            start(10); assertEquals(585_000L, nextMs)
            t = 584_000; tick(); assertTrue(ev.isEmpty()); assertEquals(1000L, nextMs)
            t += nextMs; tick(); assertEquals(listOf("w"), ev); assertEquals(15_000L, nextMs)
            t += nextMs; tick(); assertEquals(listOf("w", "f"), ev); assertEquals(Long.MAX_VALUE, nextMs)
        }
        timer(300).run { start(30); assertEquals(300_000L, warnMs); start(5); assertEquals(120_000L, warnMs); start(1); assertEquals(60_000L, warnMs) }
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

    /** "+10" прибавляет к остатку как есть, чем бы ни был сброс перед ней: движением, командой или касанием. */
    @Test fun extendAddsToWhatIsLeft() {
        timer.start(30); at(29, 40)
        timer.extend(10); assertEquals(10 * 60_000L + 20_000, timer.remainingMs)
        timer.start(30); t += 29 * 60_000L + 40_000
        timer.reset(); t += 200; timer.reset(); t += 300; timer.extend(10)
        assertEquals("сразу после сброса", 40 * 60_000L - 300, timer.remainingMs)
    }

    @Test fun lateExtendDoesNothing() {
        timer.start(1); at(1); timer.cancel(); timer.extend(10); at(20)
        assertEquals(0L, timer.remainingMs)
        assertEquals(listOf("f"), ev)
    }
}
