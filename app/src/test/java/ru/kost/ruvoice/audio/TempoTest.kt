package ru.kost.ruvoice.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class TempoTest {
    private fun tone(sr: Int, seconds: Float): ShortArray =
        ShortArray((sr * seconds).toInt()) { (sin(2 * PI * 220 * it / sr) * 30000).toInt().toShort() }

    @Test fun rateOneIsIdentity() {
        val src = tone(48000, 0.5f)
        assertSame(src, Tempo.stretch(src, 48000, 1f))
    }

    @Test fun lengthFollowsRate() {
        val src = tone(48000, 2f)
        for (rate in floatArrayOf(1.5f, 2f, 0.8f)) {
            val out = Tempo.stretch(src, 48000, rate)
            val expected = src.size / rate
            assertTrue("rate $rate: ${out.size} vs $expected", abs(out.size - expected) < expected * 0.05)
        }
    }

    /** Плеер растягивает куски одного звука порознь: на стыках не щелкает, общая длина прежняя. */
    @Test fun seamsAreSmooth() {
        for (sr in listOf(48000, 24000)) {
            // голос: тон плывет, обертоны, громкость гуляет
            var ph = 0.0
            val src = ShortArray(sr * 6) { i -> val t = i.toDouble() / sr; ph += 2 * PI * (140 + 40 * sin(2 * PI * 0.7 * t)) / sr
                ((0.35 + 0.3 * sin(2 * PI * 2.3 * t)) * (sin(ph) + 0.5 * sin(2 * ph + 1) + 0.3 * sin(5 * ph)) * 14000).toInt().toShort() }
            for (rate in listOf(0.6f, 0.9f, 1.05f, 1.2f, 1.5f, 2f, 3f)) for (ms in listOf(110, 230, 700)) {
                val step = sr * ms / 1000
                val parts = (0 until src.size step step).map { Tempo.stretch(src.copyOfRange(it, minOf(it + step, src.size)), sr, rate) }
                val x = parts.flatMap { it.asList() }
                fun bend(i: Int) = abs(x[i + 1] - 2 * x[i] + x[i - 1])
                val usual = (1 until x.size - 1).map(::bend).sorted().let { it[it.size * 99 / 100] }
                var at = 0
                for (p in parts.dropLast(1)) { at += p.size; val worst = (at - 3..at + 3).maxOf(::bend); assertTrue("$sr, ×$rate, $ms мс: $worst против $usual", worst < usual * 2) }
                assertEquals("$sr, ×$rate, $ms мс", src.size / rate.toDouble(), x.size.toDouble(), src.size / rate * 0.03)
            }
        }
    }

    @Test fun noDiscontinuitiesOnTone() {
        // чистый тон после растяжения не должен давать скачков между соседними сэмплами больше четверти шкалы
        val out = Tempo.stretch(tone(48000, 1f), 48000, 1.5f)
        for (i in 1 until out.size) assertTrue(abs(out[i] - out[i - 1]) < 8192)
    }
}
