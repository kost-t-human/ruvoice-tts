package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class EffectSessionTest {
    /** Чтение и пауза идут парами, повтор и пауза до чтения не шлются. */
    @Test fun openedAndClosedInPairs() {
        val sent = ArrayList<Boolean>(); val s = EffectSession({ throw it }) { sent += it }
        s.set(false); assertEquals("закрывать нечего", emptyList<Boolean>(), sent)
        s.set(true); s.set(true); s.set(false); s.set(false); s.set(true); s.set(false)
        assertEquals(listOf(true, false, true, false), sent)
    }

    /** Система отказала на открытии: книга читает дальше, а закрытие все равно уходит. */
    @Test fun refusalIsNotFatal() {
        val sent = ArrayList<Boolean>(); var failed = 0
        val s = EffectSession({ failed++ }) { sent += it; throw SecurityException() }
        s.set(true); s.set(false)
        assertEquals(listOf(true, false), sent); assertEquals(2, failed)
    }
}
