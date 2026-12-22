package ru.kost.ruvoice.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer

class AdtsTest {
    @get:Rule val dir = TemporaryFolder()
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }
    private fun frame(n: Int) = ByteArray(20 + n * 7) { (n * 31 + it).toByte() }
    private fun frames(f: java.io.File) = ArrayList<ByteArray>().also { l -> AdtsFile.read(f, 24000) { b, size -> l += b.copyOfRange(AdtsFile.HEADER, size); true } }

    /** AAC-LC моно без CRC, длина 107 и 1000 байт: 13 бит с заголовком. */
    @Test fun header() {
        assertEquals("FF F1 4C 40 0D 7F FC", hex(AdtsFile.header(48000, 107)))
        assertEquals("FF F1 58 40 0D 7F FC", hex(AdtsFile.header(24000, 107)))
        assertEquals("FF F1 58 40 7D 1F FC", hex(AdtsFile.header(24000, 1000)))
        assertEquals("FF F1 58 41 00 1F FC", hex(AdtsFile.header(24000, 2048)))
    }

    /** Обрыв на любом байте: остаются целые кадры, и следующий ложится сразу за ними. */
    @Test fun tornAnywhere() {
        val f = dir.newFile(); f.delete()
        AdtsFile(f, 24000).use { a -> for (i in 0..3) a.write(ByteBuffer.wrap(frame(i))); assertEquals(4, a.frames) }
        val whole = f.readBytes(); val ends = (0..4).map { n -> (0 until n).sumOf { frame(it).size + AdtsFile.HEADER } }
        assertEquals(ends.last(), whole.size)
        for (size in 0..whole.size) {
            f.writeBytes(whole.copyOf(size)); val n = ends.indexOfLast { it <= size }
            AdtsFile(f, 24000).use { a -> assertEquals("$size", n.toLong(), a.frames); assertEquals("$size", ends[n].toLong(), f.length()); a.write(ByteBuffer.wrap(frame(9))) }
            val got = frames(f)
            assertEquals("$size", n + 1, got.size); for (i in 0 until n) assertArrayEquals(frame(i), got[i]); assertArrayEquals(frame(9), got[n])
        }
    }

    /** Лишнее после места из дневника уходит; мусор и чужая частота - не кадры. */
    @Test fun cutToJournal() {
        val f = dir.newFile()
        AdtsFile(f, 24000).use { a -> for (i in 0..3) a.write(ByteBuffer.wrap(frame(i))); a.cut(2); assertEquals(2, a.frames); a.write(ByteBuffer.wrap(frame(5))); a.cut(9); assertEquals(3, a.frames) }
        assertEquals(listOf(20, 27, 55), frames(f).map { it.size })
        f.appendBytes(ByteArray(500)); AdtsFile(f, 24000).use { assertEquals(3, it.frames) }
        AdtsFile(f, 48000).use { assertEquals(0, it.frames) }; assertEquals(0, f.length())
        AdtsFile(f, 24000).use { it.write(ByteBuffer.wrap(frame(1))); it.cut(0); assertEquals(0, it.frames) }; assertEquals(0, f.length())
    }

    /** Место стыка: все слышное внутри оставленных кадров, а захваченное следующим кадром ([AdtsFile.FRAME] сэмплов) не заходит за
     * конец, если в хвосте хватает тишины. Сдвиг дальнейшего - не больше трех кадров. */
    @Test fun edge() {
        for (samples in 1L..9000L step 7) for (quiet in listOf(0L, 100L, 1023L, 2047L, 5000L)) {
            val loud = (samples - quiet).coerceAtLeast(-AacFile.DELAY.toLong()); val k = AacFile.edge(samples, loud); val at = "$samples, $quiet"
            assertTrue(at, k * AdtsFile.FRAME - AacFile.DELAY >= loud)
            if (quiet >= 2047 && samples > 5000) assertTrue(at, (k + 1) * AdtsFile.FRAME - AacFile.DELAY <= samples)
            assertTrue(at, k * AdtsFile.FRAME - samples in 0..3 * AdtsFile.FRAME)
        }
    }

    /** Мало тишины (24 кГц, пауза 0): место выпало, а не съело начало следующего предложения. Минута без места - ставится все равно. */
    @Test fun noEdgeInShortGap() {
        var kept = 0; var dropped = 0
        for (samples in 5000L..6100L step 13) for (gap in listOf(0, 300, 600, 1000, 1500, 2100, 3000)) for (ahead in listOf(0, gap / 2, gap)) {
            val loud = samples - (gap - ahead); val k = AacFile.edge(samples, loud, ahead, anyway = false); val at = "$samples, $gap, $ahead"
            if (k == null) dropped++ else { kept++; assertTrue(at, k * AdtsFile.FRAME - AacFile.DELAY >= loud && (k + 1) * AdtsFile.FRAME - AacFile.DELAY <= samples + ahead) }
            if (gap > 2048) assertTrue(at, k != null)
            assertEquals(at, AacFile.edge(samples, loud), AacFile.edge(samples, loud, ahead, anyway = true))
        }
        assertTrue("$kept $dropped", kept > 100 && dropped > 100)
    }
}
