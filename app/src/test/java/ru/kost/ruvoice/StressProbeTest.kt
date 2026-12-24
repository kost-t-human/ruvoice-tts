package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Test

/** Решение о знаке ударения по звуку. Длины и "каждый раз чуть иначе" - как у Google и MyTTS (Vosk) на A32, запись 24.12.2026. */
class StressProbeTest {
    private fun sound(len: Int, seed: Int) = ShortArray(200) + ShortArray(len) { (1000 + (it * 31 + seed) % 500).toShort() } + ShortArray(300)
    private fun Pair<ShortArray, ShortArray>.vs(plus: Pair<ShortArray, ShortArray>, acute: Pair<ShortArray, ShortArray>) = StressProbe.judge(this, plus, acute)

    @Test fun google() {
        val r = (sound(630, 1) to sound(630, 1)).vs(sound(1120, 2) to sound(1070, 3), sound(660, 4) to sound(630, 1))
        assertEquals(StressProbe.Result(plus = false, acute = true, plusAloud = true, acuteAloud = false, sure = true), r); assertEquals(Prefs.FG_ACUTE, r.best)
    }
    @Test fun vosk() {
        val r = (sound(630, 1) to sound(650, 2)).vs(sound(740, 3) to sound(660, 4), sound(750, 5) to sound(650, 6))
        assertEquals(StressProbe.Result(plus = true, acute = true, plusAloud = false, acuteAloud = false, sure = false), r); assertEquals(Prefs.FG_ACUTE, r.best)
    }
    @Test fun onlyPlus() {
        val plain = sound(630, 1) to sound(630, 1)
        assertEquals("знак ударения не замечен", Prefs.FG_PLUS, plain.vs(sound(640, 2) to sound(630, 1), sound(630, 1) to sound(630, 1)).best)
    }
    @Test fun nothing() {
        val plain = sound(630, 1) to sound(630, 1)
        assertEquals(Prefs.FG_OFF, plain.vs(sound(1100, 2) to sound(1100, 3), plain).best)
    }
}
