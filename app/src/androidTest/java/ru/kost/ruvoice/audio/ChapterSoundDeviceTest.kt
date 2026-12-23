package ru.kost.ruvoice.audio

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Свой звук между главами: что берет декодер телефона. */
@RunWith(AndroidJUnit4::class)
class ChapterSoundDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.cacheDir, "test-sounds"); private val from = File(ctx.cacheDir, "test-from")
    @Before fun make() { dir.deleteRecursively(); from.deleteRecursively(); from.mkdirs() }
    @After fun clean() { dir.deleteRecursively(); from.deleteRecursively() }

    private fun wav(name: String, rate: Int, channels: Int, sec: Int, amp: Int = 12_000) = File(from, name).apply {
        val b = ByteBuffer.allocate(44 + rate * sec * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(b.capacity() - 8).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate)
            .putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(b.capacity() - 44)
        for (i in 0 until rate * sec) repeat(channels) { b.putShort((amp * sin(2 * PI * 440 * i / rate)).toInt().toShort()) }
        writeBytes(b.array())
    }
    private fun add(f: File) = ChapterSound.add(ctx, dir, Uri.fromFile(f), f.name, "")
    private fun taken(f: File, sec: Double, cut: Boolean) {
        val (name, was) = add(f); assertEquals(f.name, cut, was)
        val a = Wav.parse(File(dir, name).readBytes())!!
        assertEquals("${f.name}: секунд", sec, a.pcm.size.toDouble() / a.sampleRate, 0.05); assertEquals("${f.name}: громкость", 0.155f, Pcm.voicedRms(Pcm.toFloat(a.pcm), a.sampleRate), 0.02f)
        assertNotNull(ChapterSound.load(File(dir, name), 24_000))
    }

    @Test fun anyRateAndChannels() {
        taken(wav("8k.wav", 8000, 1, 2), 2.0, false); taken(wav("96k.wav", 96_000, 2, 2), 2.0, false); taken(wav("44k.wav", 44_100, 2, 12), 10.0, true)
    }

    /** Час звука: разбирается только начало, ждать весь файл не приходится. */
    @Test fun hourLong() {
        val f = wav("час.wav", 8000, 1, 12); val whole = 44 + 8000L * 3600 * 2
        RandomAccessFile(f, "rw").use { r ->
            fun le(at: Long, v: Long) { r.seek(at); for (k in 0..3) r.write((v shr 8 * k).toInt() and 0xff) }
            r.setLength(whole); le(4, whole - 8); le(40, whole - 44)
        }
        val t = SystemClock.elapsedRealtime(); taken(f, 10.0, true)
        assertTrue("${SystemClock.elapsedRealtime() - t} мс", SystemClock.elapsedRealtime() - t < 10_000)
    }

    /** Сжатый звук из прошивки: ogg, а где есть, и mp3. */
    @Test fun systemSounds() {
        val all = listOf("/system/media/audio", "/product/media/audio", "/system/product/media/audio").flatMap { d -> File(d).walk().filter { it.isFile && it.canRead() }.toList() }
        val some = listOf("ogg", "mp3").flatMap { e -> all.filter { it.extension.lowercase() == e && it.length() > 5000 }.take(3) }
        assumeTrue("звуков прошивки нет", some.isNotEmpty())
        for (f in some) { val (name) = add(f); val p = ChapterSound.load(File(dir, name), 48_000); assertNotNull(f.name, p); assertTrue(f.name, p!!.any { it.toInt() != 0 }) }
    }

    /** Не звук, пустой, оборванный, удаленный и молчащий: понятный отказ, прежний звук цел. */
    @Test fun refusals() {
        val (was) = add(wav("гонг.wav", 8000, 1, 1))
        val gone = File(from, "нет.mp3"); val text = File(from, "a.mp3").apply { writeText("это не звук\n".repeat(500)) }; val empty = File(from, "b.mp3").apply { createNewFile() }
        val torn = File(from, "c.wav").apply { writeBytes(wav("d.wav", 8000, 1, 1).readBytes().copyOf(30)) }
        for (f in listOf(gone, text, empty, torn)) try { add(f); fail("${f.name} взят") } catch (e: UserError) { assertEquals(f.name, R.string.ps_chapter_bad, e.res) }
        try { add(wav("тихо.wav", 8000, 1, 1, amp = 0)); fail("тишина взята") } catch (e: UserError) { assertEquals(R.string.ps_chapter_silent, e.res) }
        assertEquals(listOf(was), ChapterSound.list(dir)); assertEquals("лишнего не осталось", 1, dir.list()!!.size)
    }
}
