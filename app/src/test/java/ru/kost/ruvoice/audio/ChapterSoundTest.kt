package ru.kost.ruvoice.audio

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Свой звук между главами: приведение к моно, частоте и громкости, обрезка, битые файлы. Декодер - ChapterSoundDeviceTest. */
class ChapterSoundTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun tone(rate: Int, sec: Double, amp: Float = 0.5f, hz: Int = 440) = FloatArray((rate * sec).toInt()) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }
    private fun rms(p: ShortArray, rate: Int) = Pcm.voicedRms(Pcm.toFloat(p), rate)
    private fun refused(res: Int, what: () -> Unit) = try { what(); fail("взят") } catch (e: UserError) { assertEquals(res, e.res) }

    /** Тихий и громкий файл любой частоты звучат как голос, длина та же, лишней частоты нет. */
    @Test fun levelAndRate() {
        for ((rate, amp) in listOf(8000 to 0.05f, 22050 to 0.5f, 44100 to 1f, 96_000 to 0.03f)) {
            val s = ChapterSound.fit(tone(rate, 1.0, amp), rate)
            assertEquals(minOf(rate, 48_000), s.rate); assertEquals("$rate", s.rate, s.pcm.size); assertFalse(s.cut)
            assertEquals("$rate", 0.155f, rms(s.pcm, s.rate), 0.01f)
        }
        val quiet = ChapterSound.fit(tone(8000, 1.0, 0.001f), 8000); assertTrue("шипение не вытянуто", rms(quiet.pcm, 8000) < 0.01f)
        val blow = ChapterSound.fit(tone(8000, 1.0, 0.01f).also { it[4000] = 1f }, 8000)   // удар посреди тихого звука
        assertTrue("без перегруза", blow.pcm.all { abs(it.toInt()) <= 32000 })
    }

    @Test fun longIsCutAndFades() {
        val s = ChapterSound.fit(tone(8000, 12.0), 8000)
        assertTrue(s.cut); assertEquals(80_000, s.pcm.size); assertEquals(0, s.pcm.last().toInt())
        fun peak(from: Int) = s.pcm.slice(from until from + 400).maxOf { abs(it.toInt()) }
        val tail = (72_000 until 80_000 step 1600).map(::peak)
        assertEquals("все тише и тише", tail.sortedDescending(), tail); assertTrue(tail.last() < tail.first() / 3); assertTrue("до того ровно", abs(peak(71_000) - peak(30_000)) < 300)
        assertFalse("ровно десять", ChapterSound.fit(tone(8000, 10.0), 8000).cut)
    }

    @Test fun silentAndEmpty() {
        refused(R.string.ps_chapter_silent) { ChapterSound.fit(FloatArray(8000), 8000) }; refused(R.string.ps_chapter_silent) { ChapterSound.fit(FloatArray(0), 96_000) }
        refused(R.string.ps_chapter_silent) { ChapterSound.fit(FloatArray(100) { Float.NaN }, 8000) }; refused(R.string.ps_chapter_bad) { ChapterSound.fit(tone(100, 1.0), 100) }
    }

    /** Стерео и больше - среднее каналов, 16 бит и float, с любого места буфера; чего в новой частоте не бывает, то пропадает. */
    @Test fun monoAndLower() {
        val b = ByteBuffer.allocate(2 + 8).order(ByteOrder.nativeOrder()).putShort(7).putShort(16384).putShort(0).putShort(-16384).putShort(-16384); b.flip(); b.position(2)
        assertArrayEquals(floatArrayOf(0.25f, -0.5f), ChapterSound.mono(b, 2, false), 1e-6f)
        val f = ByteBuffer.allocate(24).order(ByteOrder.nativeOrder()); listOf(1f, 0f, -0.1f, 0.3f, 0.3f, 0.3f).forEach(f::putFloat); f.flip()
        assertArrayEquals(floatArrayOf(0.3f, 0.3f), ChapterSound.mono(f, 3, true), 1e-6f)
        assertTrue(ChapterSound.lower(FloatArray(960) { if (it % 2 == 0) 1f else -1f }, 96_000, 48_000).all { it == 0f })
        assertEquals("вверх - не его дело", 441, ChapterSound.lower(FloatArray(441) { 1f }, 44_100, 48_000).size)
        assertTrue(ChapterSound.lower(FloatArray(441) { 1f }, 44_100, 24_000).let { it.size == 240 && it.all { v -> v == 1f } })
    }

    /** Записанное звучит в частоте любого трека, с тишиной в конце; пропавший и битый файл - ничего, а не падение. */
    @Test fun loadsForAnyTrack() {
        val dir = tmp.newFolder(); val s = ChapterSound.fit(tone(44_100, 1.0), 44_100)
        val f = File(dir, ChapterSound.publish(dir, "a/Гонг.mp3", s)); assertEquals("Гонг.wav", f.name); assertEquals("Гонг", ChapterSound.name(f.name))
        assertArrayEquals(s.pcm, Wav.parse(f.readBytes())!!.pcm)
        for (rate in listOf(8000, 24_000, 48_000)) {
            val p = ChapterSound.load(f, rate)!!
            assertEquals((rate * 1.3).toInt(), p.size); assertTrue(p.takeLast(rate / 4).all { it.toInt() == 0 }); assertEquals("$rate", 0.155f, rms(p, rate), 0.012f)
        }
        assertEquals("громкость голоса из настроек", 0.31f, rms(ChapterSound.load(f, 48_000, 2f)!!, 48_000), 0.02f)
        val whole = f.readBytes()
        for (bad in listOf(ByteArray(0), "не звук".toByteArray(), whole.copyOf(20), whole.copyOf(44))) { f.writeBytes(bad); assertNull("${bad.size}", ChapterSound.load(f, 48_000)) }
        f.delete(); assertNull(ChapterSound.load(f, 48_000)); assertNull(ChapterSound.file(dir, "Гонг.wav"))
    }

    /** Звуки копятся, их выбирают по очереди: другой звук с тем же именем прежнего не подменяет, тот же второй раз не копируется, больше двенадцати нельзя. */
    @Test fun severalSounds() {
        val dir = tmp.newFolder(); fun put(name: String, hz: Int) = ChapterSound.publish(dir, name, ChapterSound.fit(tone(8000, 0.2, hz = hz), 8000))
        val a = put("гонг.mp3", 300); assertEquals(a, put("гонг.ogg", 300)); assertEquals(listOf(a), ChapterSound.list(dir))
        val b = put("гонг.mp3", 500); assertEquals("гонг (2).wav", b); val c = put("...", 700); assertEquals("sound.wav", c)
        assertEquals("прежние на месте", listOf(c, b, a).sorted(), ChapterSound.list(dir)); assertEquals(3, ChapterSound.chosen(dir, "*").size)
        assertEquals(listOf(b), ChapterSound.chosen(dir, b).map { it.name }); assertEquals(emptyList<File>(), ChapterSound.chosen(dir, "нет.wav")); assertEquals(emptyList<File>(), ChapterSound.chosen(dir, ""))
        for (i in 4..12) put("$i", 100 * i); assertEquals(12, ChapterSound.list(dir).size)
        refused(R.string.ps_chapter_full) { put("тринадцатый", 1700) }; assertEquals("тот же - не лишний", a, put("гонг.wav", 300))
        ChapterSound.delete(dir, a); assertFalse(a in ChapterSound.list(dir)); put("тринадцатый", 1700)
        assertEquals(listOf("a", "b", "c", "a", "b"), (0..4).map { ChapterSound.turn(listOf("a", "b", "c"), it) }); assertNull(ChapterSound.turn(emptyList<String>(), 3))
        File(dir.parentFile, "x.wav").writeText("x")
        for (n in listOf("", "../x.wav", "гонг", "/etc/hosts", "нет.wav", "a\u0000.wav")) assertNull(n, ChapterSound.file(dir, n))
    }
}
