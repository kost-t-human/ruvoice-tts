package ru.kost.ruvoice.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Громкость и тембр книги поверх готового звука плеера. */
class BookSoundTest {
    private val sr = 48000
    private fun tone(hz: Double, amp: Double, n: Int = sr) = ShortArray(n) { (32767 * amp * sin(2 * PI * hz * it / sr)).toInt().toShort() }
    private fun peak(a: ShortArray, from: Int = 0) = (from until a.size).maxOf { abs(a[it].toInt()) }
    private fun jump(a: ShortArray) = (1 until a.size).maxOf { abs(a[it] - a[it - 1]) }

    @Test fun plainIsUntouched() { val a = tone(200.0, 1.0); assertSame(a, BookSound().apply(a, sr)) }

    @Test fun louderWithoutRasp() {
        val a = tone(200.0, 0.2); val b = BookSound(3f).apply(a, sr)
        assertEquals(a.size, b.size); assertEquals(3.0, peak(b).toDouble() / peak(a), 0.01)
        val loud = BookSound(3f).apply(tone(200.0, 0.8), sr)
        assertTrue("под потолком", peak(loud) <= 32767 * 0.971)
        assertTrue("форма волны не срезана", jump(loud) <= jump(tone(200.0, 0.98)))
    }

    /** Сменили посреди куска: сыгранное прежнее, остаток новый, между ними не ступенька. Звук на ленте не портится. */
    @Test fun joinIsSmooth() {
        val a = tone(200.0, 0.2); val b = BookSound(3f).apply(a, sr); val at = sr / 2 + 60   // у гребня волны
        val copy = b.copyOf(); val j = Pcm.join(a, b, at, 480)
        assertArrayEquals(a.copyOf(at), j.copyOf(at)); assertArrayEquals(b.copyOfRange(at + 480, sr), j.copyOfRange(at + 480, sr))
        assertTrue("${jump(j)} и ${jump(b)}", jump(j) <= jump(b) + 50)
        assertArrayEquals(copy, b)
        assertEquals("у самого конца", a.size, Pcm.join(a, b, a.size - 5, 480).size)
    }
}
