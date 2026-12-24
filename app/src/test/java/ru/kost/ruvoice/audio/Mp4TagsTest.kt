package ru.kost.ruvoice.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

/** a32.m4a - две секунды синуса, собранные [AdtsFile.toM4a] на Samsung A32. Свой разбор: ffprobe и телефон смотрят на то же, но не здесь. */
class Mp4TagsTest {
    @get:Rule val dir = TemporaryFolder()
    private val source = javaClass.getResource("/a32.m4a")!!.readBytes()
    private fun file(b: ByteArray = source): File = dir.newFile().apply { writeBytes(b) }
    private val cover = ByteArray(300) { it.toByte() }

    private fun boxes(b: ByteArray, from: Int = 0, to: Int = b.size): List<Triple<String, Int, Int>> {
        var at = from; val out = ArrayList<Triple<String, Int, Int>>(); val i = ByteBuffer.wrap(b)
        while (at < to) {
            val long = i.getInt(at) == 1; val n = if (long) i.getLong(at + 8).toInt() else i.getInt(at); assertTrue("$at $n", n >= 8 && at + n <= to)   // у mdat MediaMuxer длина в 64 бита
            out += Triple(String(b, at + 4, 4, Charsets.ISO_8859_1), at + if (long) 16 else 8, at + n); at += n
        }
        return out
    }
    /** Содержимое ящиков по пути [path]; у meta впереди версия. */
    private fun all(b: ByteArray, path: String): List<ByteArray> = path.split('/').fold(listOf(0 to b.size)) { l, name ->
        l.flatMap { (from, to) -> boxes(b, from, to).filter { it.first == name }.map { (if (name == "meta") it.second + 4 else it.second) to it.third } }
    }.map { (from, to) -> b.copyOfRange(from, to) }
    private fun one(b: ByteArray, path: String) = all(b, path).single()
    private fun tag(b: ByteArray, name: String) = all(b, "moov/udta/meta/ilst/$name/data").singleOrNull()?.let { ByteBuffer.wrap(it).getInt(0) to it.copyOfRange(8, it.size) }
    private fun text(b: ByteArray, name: String) = tag(b, name)?.also { assertEquals(1, it.first) }?.second?.decodeToString()

    private fun nero(b: ByteArray): List<Pair<Long, String>> = all(b, "moov/udta/chpl").singleOrNull()?.let(ByteBuffer::wrap)?.run {
        assertEquals(1, get().toInt()); assertEquals(0, getInt()); val n = getInt()
        List(n) { getLong() / 10_000 to ByteArray(get().toInt() and 0xFF).also(::get).decodeToString() }.also { assertEquals(0, remaining()) }
    }.orEmpty()
    /** Те же главы дорожкой: по длительностям и местам в файле. */
    private fun track(b: ByteArray): List<Pair<Long, String>> {
        val traks = all(b, "moov/trak"); if (traks.size == 1) return emptyList()
        assertEquals(2, traks.size); val (sound, t) = traks
        val id = ByteBuffer.wrap(one(t, "tkhd")).getInt(12); assertEquals(id, ByteBuffer.wrap(one(sound, "tref/chap")).getInt()); assertTrue(id != ByteBuffer.wrap(one(sound, "tkhd")).getInt(12))
        assertTrue(ByteBuffer.wrap(one(b, "moov/mvhd")).let { it.getInt(it.capacity() - 4) } > id)
        assertEquals("text", String(one(t, "mdia/hdlr"), 8, 4)); assertEquals(1000, ByteBuffer.wrap(one(t, "mdia/mdhd")).getInt(12))
        val sizes = ByteBuffer.wrap(one(t, "mdia/minf/stbl/stsz")).run { List(getInt(8)) { getInt(12 + it * 4) } }
        val times = ByteBuffer.wrap(one(t, "mdia/minf/stbl/stts")).run { List(getInt(4)) { assertEquals(1, getInt(8 + it * 8)); getInt(12 + it * 8) } }
        assertEquals(sizes.size, times.size); assertEquals(ByteBuffer.wrap(one(t, "mdia/mdhd")).getInt(16), times.sum())
        var at = ByteBuffer.wrap(one(t, "mdia/minf/stbl/stco")).getInt(8); var ms = 0L
        return sizes.indices.map { i -> (ms to String(b, at + 2, ByteBuffer.wrap(b).getShort(at).toInt())).also { at += sizes[i]; ms += times[i] } }
    }
    private fun soundSame(b: ByteArray) {
        // места кадров в stco от начала файла: ни они, ни сами кадры не сдвинулись
        val moov = boxes(source).last().also { assertEquals("moov", it.first) }.second - 8
        assertArrayEquals(source.copyOf(moov), b.copyOf(moov)); assertArrayEquals(all(source, "moov/trak/mdia")[0], all(b, "moov/trak/mdia")[0]); assertEquals("moov", boxes(b).last().first)
    }

    @Test fun everything() {
        val f = file(); val chapters = listOf(0L to "Вечер", 700L to "Глава\u00A0«два» \uD83D\uDE00", 1500L to "")
        assertTrue(Mp4Tags.write(f, "Туман", "Петров", "Туман: том 1", 3 to 12, "CC BY", cover, chapters))
        val b = f.readBytes(); soundSame(b)
        assertEquals(listOf("Туман", "Петров", "Туман: том 1", "CC BY"), listOf("nam", "ART", "alb", "cmt").map { text(b, "\u00A9$it") })
        assertEquals(0 to listOf<Byte>(0, 0, 0, 3, 0, 12, 0, 0), tag(b, "trkn")!!.let { it.first to it.second.toList() })
        assertEquals(13, tag(b, "covr")!!.first); assertArrayEquals(cover, tag(b, "covr")!!.second)
        assertEquals(chapters, nero(b)); assertEquals(chapters, track(b))
        // второй раз - вместо прежнего
        assertTrue(Mp4Tags.write(f, "Мост", "", "", null, "", null, emptyList())); assertEquals("Мост", text(f.readBytes(), "\u00A9nam")); assertEquals(1, all(f.readBytes(), "moov/udta/meta/ilst")[0].let { boxes(it).size })
    }

    @Test fun noChapters() {
        val f = file(); assertTrue(Mp4Tags.write(f, "Туман", "", "", null, "", null, emptyList()))
        val b = f.readBytes(); soundSame(b); assertEquals(listOf("ftyp", "mdat", "moov").size, boxes(b).count { it.first in listOf("ftyp", "mdat", "moov") }); assertTrue(nero(b).isEmpty() && track(b).isEmpty())
    }

    /** Глав больше, чем влезает, - соседние вместе, поровну; имя - до 255 байт целыми знаками. Глава за концом звука пропадает. */
    @Test fun manyAndLong() {
        val f = file(); assertTrue(Mp4Tags.write(f, "", "", "", null, "", null, List(300) { it * 6L to "Глава $it" }))
        val got = nero(f.readBytes()); assertEquals(got, track(f.readBytes())); assertEquals(255, got.size); assertEquals(0L to "Глава 0", got[0])
        assertTrue(got.zipWithNext().all { (a, b) -> b.first - a.first in 6..12 }); assertTrue(got.last().first >= 298 * 6)
        for ((name, want) in listOf("я".repeat(200) to "я".repeat(127), "a" + "\uD83D\uDE00".repeat(70) to "a" + "\uD83D\uDE00".repeat(63), "x".repeat(255) to "x".repeat(255), "x".repeat(256) to "x".repeat(255))) {
            val g = file(); assertTrue(Mp4Tags.write(g, "", "", "", null, "", null, listOf(0L to name, 500L to "б", 99_000L to "за концом")))
            assertEquals(listOf(0L to want, 500L to "б"), nero(g.readBytes())); assertEquals(nero(g.readBytes()), track(g.readBytes()))
        }
    }

    /** Короткий файл на Android 15: moov перед звуком, за ним пусто. Звук с места не сходит. */
    @Test fun indexInFront() {
        val moov = boxes(source).last(); val head = source.copyOf(moov.second - 8); val tail = source.copyOfRange(moov.second - 8, source.size); val first = boxes(source)[0]
        val b = source.copyOf(first.third) + tail + head.copyOfRange(first.third, head.size); val f = file(b); val chapters = listOf(0L to "а", 500L to "б")
        assertTrue(Mp4Tags.write(f, "Туман", "Петров", "", 2 to 2, "", cover, chapters)); val got = f.readBytes()
        assertEquals("Туман", text(got, "\u00A9nam")); assertEquals(chapters, nero(got)); assertEquals(chapters, track(got)); assertEquals("moov", boxes(got).last().first); assertEquals("free", boxes(got)[1].first)
        val at = first.third + 4; assertArrayEquals(b.copyOf(at) + "free".toByteArray() + b.copyOfRange(at + 4, b.size), got.copyOf(b.size))
        assertTrue(Mp4Tags.write(f, "Мост", "", "", null, "", null, emptyList())); assertEquals("Мост", text(f.readBytes(), "\u00A9nam"))
    }

    /** Чужое устройство: из фрагментов, обрезан, не mp4 - ни байта не тронуто. Недописанный готовым не считается. */
    @Test fun strangeFileStays() {
        val top = boxes(source); val moov = top.last(); val head = source.copyOf(moov.second - 8); val tail = source.copyOfRange(moov.second - 8, source.size)
        val mvex = ByteBuffer.allocate(8).putInt(8).put("mvex".toByteArray()).array()
        val parts = tail.copyOf().also { ByteBuffer.wrap(it).putInt(tail.size + 8) } + mvex
        for ((what, b) in listOf("фрагменты" to head + parts, "обрезан" to source.copyOf(source.size - 5), "без moov" to head, "не mp4" to "не mp4 совсем".toByteArray(), "пусто" to ByteArray(0))) {
            val f = file(b); val done = try { Mp4Tags.write(f, "Туман", "", "", null, "", null, listOf(0L to "а", 5L to "б")) } catch (e: java.io.IOException) { null }
            assertEquals(what, if (what == "фрагменты") false else null, done); assertArrayEquals(what, b, f.readBytes())
        }
    }
}
