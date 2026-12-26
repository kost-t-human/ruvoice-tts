package ru.kost.ruvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.audio.Tempo
import kotlin.math.sin

/** Размер окна вокодера ([SynthJob.window]) и звук частями. */
class WindowTest {
    @Test fun windowKeepsUp() {
        assertEquals("скорость неизвестна - целиком", 500, SynthJob.window(500, 0f, 12.5f, 0))
        assertEquals("не успевает - целиком", 500, SynthJob.window(500, 9f, 12.5f, 5000))
        assertEquals("короткое - целиком", 60, SynthJob.window(60, 5f, 12.5f, 0))
        for (cost in listOf(0.5f, 2.3f, 5f)) for (tempo in listOf(1f, 1.7f, 2.4f)) {
            val play = 12.5f / tempo; val left = 100_000
            // звук первого окна не кончится раньше, чем посчитано второе, и так до конца
            var ahead = 0f; var n = SynthJob.window(left, cost, play, 0)
            if (n == left) continue
            ahead += n * play
            repeat(30) { n = SynthJob.window(left, cost, play, ahead.toInt()); ahead -= (n + 54) * cost; assertTrue("$cost ×$tempo: $ahead", ahead > 0); ahead += n * play; assertTrue(n >= 40) }
            assertTrue("запас растет", ahead > 1000)
        }
        assertEquals("остаток успевает", 144, SynthJob.window(144, 2.3f, 12.5f, 460))
        assertEquals(600, SynthJob.window(5000, 2f, 12.5f, Int.MAX_VALUE))
    }

    @Test fun longPauseInSamples() {
        assertEquals(60 * 48_000, SynthJob.samples(48_000, 60_000)); assertEquals(100 * 48_000, SynthJob.samples(48_000, 100_000)); assertEquals(7_200, SynthJob.samples(24_000, 300))
    }

    @Test fun partsJoined() {
        assertArrayEquals(shortArrayOf(1, 2, 3, 4), SynthJob.joined(listOf(shortArrayOf(1, 2), shortArrayOf(), shortArrayOf(3, 4)))); assertEquals(0, SynthJob.joined(emptyList()).size)
    }

    @Test fun tempoInParts() {
        val pcm = ShortArray(48_000) { (8000 * sin(it * 0.02) * sin(it * 0.0003)).toInt().toShort() }
        for (rate in listOf(0.7f, 1f, 1.6f, 3f)) {
            val whole = Tempo.Stream(48_000, rate).add(pcm, true); val s = Tempo.Stream(48_000, rate); var out = ShortArray(0)
            for ((a, b) in listOf(0 to 9000, 9000 to 9100, 9100 to 30_000, 30_000 to 48_000)) out += s.add(pcm.copyOfRange(a, b), b == 48_000)
            assertEquals("$rate", whole.size.toDouble(), out.size.toDouble(), 3.0)
            val n = minOf(whole.size, out.size) - 200; assertArrayEquals("$rate", whole.copyOf(n), out.copyOf(n))
        }
    }

    @Test fun cutsWhereQuiet() {
        val a = FloatArray(24_000) { if (it in 20_000..20_600) 0.001f else 0.5f }
        assertTrue(Pcm.quietCut(a, 48_000) in 20_000..20_600)
        assertTrue(Pcm.quietCut(FloatArray(100), 48_000) in 1..100)
    }
}
