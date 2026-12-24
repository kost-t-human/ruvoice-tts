package ru.kost.ruvoice.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ResamplerTest {
    private fun tone(hz: Double, rate: Int, n: Int) = FloatArray(n) { (0.5 * sin(2 * PI * hz * it / rate)).toFloat() }

    /** Тон остается тоном той же высоты и громкости: речь до 8 кГц не глохнет, призвука нет. */
    @Test fun toneStays() {
        for ((from, to) in listOf(22050 to 48000, 24000 to 48000, 16000 to 48000, 22050 to 24000, 48000 to 24000, 44100 to 48000)) for (hz in listOf(200.0, 3000.0, minOf(from, to) * 0.36)) {
            val y = Resampler(from, to).add(tone(hz, from, from), true); val z = tone(hz, to, y.size)
            assertTrue("$from в $to: ${y.size}", abs(y.size - to) <= to / 1000)
            val worst = (to / 100 until to * 98 / 100).maxOf { abs(y[it] - z[it]) }
            assertTrue("$from в $to, $hz Гц: $worst", worst < 0.02f)
        }
    }

    @Test fun partsEqualWhole() {
        val x = tone(1234.0, 22050, 10_000); val whole = Resampler(22050, 48000).add(x, true)
        val r = Resampler(22050, 48000); var got = FloatArray(0); var i = 0
        for (n in listOf(1, 7, 500, 3, 4000, 0, 5489)) { got += r.add(x.copyOfRange(i, i + n), false); i += n }
        assertEquals(x.size, i); got += r.add(FloatArray(0), true)
        assertArrayEquals(whole, got, 1e-6f)
    }

    @Test fun sameRateAsIs() { val x = tone(300.0, 24000, 100); assertArrayEquals(x, Resampler(24000, 24000).add(x, true), 0f) }
}
