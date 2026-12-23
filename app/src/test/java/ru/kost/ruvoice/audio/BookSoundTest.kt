package ru.kost.ruvoice.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Громкость и тембр книги поверх готового звука плеера. */
class BookSoundTest {
    private val sr = 48000
    private fun tone(hz: Double, amp: Double, n: Int = sr) = ShortArray(n) { (32767 * amp * sin(2 * PI * hz * it / sr)).toInt().toShort() }
    private fun zero() = DoubleArray(BookSound.STATE)
    private fun peak(a: ShortArray, from: Int = 0) = (from until a.size).maxOf { abs(a[it].toInt()) }
    private fun jump(a: ShortArray) = (1 until a.size).maxOf { abs(a[it] - a[it - 1]) }

    @Test fun plainIsUntouched() { val a = tone(200.0, 1.0); assertSame(a, BookSound().apply(a, sr, zero())) }

    @Test fun louderWithoutRasp() {
        val a = tone(200.0, 0.2); val b = BookSound(3f).apply(a, sr, zero())
        assertEquals(a.size, b.size); assertEquals(3.0, peak(b).toDouble() / peak(a), 0.01)
        val loud = BookSound(3f).apply(tone(200.0, 0.8), sr, zero())
        assertTrue("под потолком", peak(loud) <= 32767 * 0.971)
        assertTrue("форма волны не срезана", jump(loud) <= jump(tone(200.0, 0.98)))
    }

    /** Сменили посреди куска: сыгранное прежнее, остаток новый, между ними не ступенька. Звук на ленте не портится. */
    @Test fun joinIsSmooth() {
        val a = tone(200.0, 0.2); val b = BookSound(3f).apply(a, sr, zero()); val at = sr / 2 + 60   // у гребня волны
        val copy = b.copyOf(); val j = Pcm.join(a, b, at, 480)
        assertArrayEquals(a.copyOf(at), j.copyOf(at)); assertArrayEquals(b.copyOfRange(at + 480, sr), j.copyOfRange(at + 480, sr))
        assertTrue("${jump(j)} и ${jump(b)}", jump(j) <= jump(b) + 50)
        assertArrayEquals(copy, b)
        assertEquals("у самого конца", a.size, Pcm.join(a, b, a.size - 5, 480).size)
    }

    /** Те же децибелы, что у образцов из ffmpeg (highpass и два equalizer), на обеих частотах. */
    @Test fun clearFollowsSamples() {
        for (rate in listOf(24000, 48000)) for ((hz, db) in listOf(50.0 to -19.3, 75.0 to -12.7, 150.0 to -4.4, 300.0 to -3.1, 1000.0 to 1.2, 2300.0 to 3.9, 4000.0 to 2.5)) {
            val a = ShortArray(rate) { (8000 * sin(2 * PI * hz * it / rate)).toInt().toShort() }
            val b = BookSound(clear = true).apply(a, rate, zero())
            fun rms(x: ShortArray) = sqrt(x.drop(rate / 2).sumOf { it.toDouble() * it })
            assertEquals("$hz Гц при $rate", db, 20 * log10(rms(b) / rms(a)), 0.15)
        }
    }

    /** Куски подряд звучат как один: хвост фильтра переходит через стык. Тишина остается тишиной, громкое - под потолком. */
    @Test fun clearHasNoSeams() {
        val a = tone(180.0, 0.4); val on = BookSound(clear = true); val whole = on.apply(a, sr, zero())
        val st = zero(); val parts = listOf(0, 7001, 7001, 30000, sr).zipWithNext { x, y -> on.apply(a.copyOfRange(x, y), sr, st) }
        assertArrayEquals(whole, parts.reduce { x, y -> x + y })
        assertTrue(on.apply(ShortArray(sr), sr, zero()).all { it.toInt() == 0 })
        assertTrue(peak(BookSound(3f, true).apply(tone(2300.0, 0.9), sr, zero())) <= 32767 * 0.971)
        BookSound().apply(a, sr, st); assertTrue("выключен - хвоста нет", st.all { it == 0.0 })
    }

    @Test fun switchedInsideChunk() {
        val a = tone(180.0, 0.6); val b = BookSound(clear = true).apply(a, sr, zero()); val at = sr / 3
        assertTrue("без перехода щелкнуло бы", kotlin.math.abs(a[at] - b[at]) > 5 * jump(a))
        for ((x, y) in listOf(a to b, b to a)) Pcm.join(x, y, at, 480).let { assertTrue("щелчок: ${jump(it)}, было ${jump(a)}", jump(it) <= jump(a) * 1.2) }
    }
}
