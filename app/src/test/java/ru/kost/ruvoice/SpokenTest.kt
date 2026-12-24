package ru.kost.ruvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenTest {
    private fun tone(n: Int) = ShortArray(n) { if (it % 40 < 20) 8000 else -8000 }
    private fun all(parts: List<SynthJob.SegOut.Proxied?>) = parts.filterNotNull()

    /** Места от движка: слово звучит там, где он сказал, и попадает в свою часть звука. */
    @Test fun wordsWhereEngineSays() {
        val s = Spoken("Он закр+ыл дверь.", 24000, 1f, 1f)
        s.word(0, 100); s.word(3, 5000); s.word(9, 5200); s.word(11, 12000)
        val p = all(listOf(s.add(tone(10_000), 24000), s.add(tone(10_000), 24000), s.end()))
        assertEquals(listOf("он" to 100, "закрыл" to 5000, "дверь" to 12000), p.flatMap { it.words })
        assertEquals(listOf("он", "закрыл"), p[0].words.map { it.first })
        assertEquals(20_000, p.sumOf { it.pcm.size })
    }

    /** Одно место на всю фразу - движок мест не знает: по буквам, а целиком - по долям длины. */
    @Test fun wordsByLetters() {
        val s = Spoken("раз два три.", 24000, 1f, 1f); s.word(0, 0)
        assertNull(s.add(ShortArray(2400), 24000))   // тишину в начале придерживаем до речи
        val p = all(listOf(s.add(tone(30), 24000), s.end()))
        assertEquals(1, p.size); assertEquals(2430, p[0].pcm.size)
        val w = Spoken("раз два три.", 48000, 1f, 1f); w.word(0, 0)
        val q = all(listOf(w.add(tone(24_000), 24000), w.end())).flatMap { it.words }
        assertEquals(listOf("раз", "два", "три"), q.map { it.first })
        assertTrue("$q", q[0].second < 200 && q[1].second in 8_000..20_000 && q[2].second > q[1].second)
    }

    /** Части, сложенные вместе, - тот же звук; громкость на месте. */
    @Test fun partsAddUp() {
        val x = tone(30_000); val s = Spoken("раз", 24000, 1f, 0.5f); val got = ArrayList<Short>()
        for (i in 0 until 30) s.add(x.copyOfRange(i * 1000, i * 1000 + 1000), 24000)?.let { got += it.pcm.asList() }
        got += s.end()!!.pcm.asList()
        assertArrayEquals(ShortArray(20_000) { (x[it + 5000] / 2).toShort() }, got.subList(5000, 25_000).toShortArray())
        assertEquals(30_000, got.size)
    }
}
