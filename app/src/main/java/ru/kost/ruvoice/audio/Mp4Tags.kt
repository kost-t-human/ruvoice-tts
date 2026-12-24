package ru.kost.ruvoice.audio

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Название, автор, обложка и главы в готовом m4a: MediaMuxer их не пишет. Звук не трогается. */
object Mp4Tags {
    /** Больше глав в chpl не записать: их число там - байт. */
    private const val CHAPTERS = 255

    /** Пустое не пишется. [track] - номер и сколько всего; [cover] - JPEG; [chapters] - с какой миллисекунды и название, по
     * порядку. False - файл устроен не так, как у MediaMuxer (он из фрагментов), и не тронут. Исключение - файл испорчен.
     * У короткого файла Android 15 ставит moov перед звуком: новый ложится в конец, прежний становится пустым местом. */
    fun write(file: File, title: String, author: String, album: String, track: Pair<Int, Int>?, comment: String, cover: ByteArray?, chapters: List<Pair<Long, String>>): Boolean = RandomAccessFile(file, "rw").use { f ->
        val (old, size) = moov(f) ?: return false; val at = if (old + size == f.length()) old else f.length()
        f.seek(old + 8); val moov = ByteArray((size - 8).toInt()).also(f::readFully)
        val kids = boxes(moov) ?: return false
        val mvhd = kids.firstOrNull { it.type == "mvhd" } ?: return false; val sound = kids.firstOrNull { it.type == "trak" } ?: return false
        if (kids.any { it.type == "mvex" }) return false
        val b = ByteBuffer.wrap(moov); val long = moov[mvhd.from + 8].toInt() == 1
        val scale = b.getInt(mvhd.from + if (long) 28 else 20).also { if (it <= 0) return false }
        val ms = (if (long) b.getLong(mvhd.from + 32) else b.getInt(mvhd.from + 24).toLong() and 0xFFFFFFFFL) * 1000 / scale
        val all = chapters.filter { it.first < ms }; val n = minOf(all.size, CHAPTERS)
        val marks = List(n) { i -> all[(i.toLong() * all.size / n).toInt()].let { (t, name) -> t to cut(name) } }   // лишние - к соседним, поровну
        // названия глав дорожкой QuickTime лежат своим mdat перед moov: так он остается последним
        val names = marks.map { (_, name) -> bytes { writeShort(name.size); write(name); writeInt(12); writeBytes("encd"); writeInt(0x100) } }
        val id = b.getInt(mvhd.to - 4)
        f.seek(at)
        if (n > 0) f.write(box("mdat") { names.forEach { write(it) } })
        f.write(box("moov") {
            for (k in kids) when {
                k.type == "udta" -> {}
                n > 0 && k === mvhd -> { write(moov, k.from, k.to - k.from - 4); writeInt(id + 1) }
                n > 0 && k === sound -> write(box("trak") { write(moov, k.from + 8, k.to - k.from - 8); write(box("tref") { write(box("chap") { writeInt(id) }) }) })
                else -> write(moov, k.from, k.to - k.from)
            }
            if (n > 0) write(chapterTrack(id, scale, ms, marks.map { it.first }, names.map { it.size }, at + 8))
            write(box("udta") {
                write(box("meta") {
                    writeInt(0)
                    write(box("hdlr") { writeLong(0); writeBytes("mdirappl"); write(ByteArray(9)) })
                    write(box("ilst") {
                        for ((name, s) in listOf("\u00A9nam" to title, "\u00A9ART" to author, "\u00A9alb" to album, "\u00A9cmt" to comment)) if (s.isNotBlank()) write(item(name, 1, s.toByteArray()))
                        if (track != null) write(item("trkn", 0, bytes { writeShort(0); writeShort(track.first); writeShort(track.second); writeShort(0) }))
                        if (cover != null) write(item("covr", 13, cover))
                    })
                })
                if (n > 0) write(box("chpl") { writeByte(1); writeInt(0); writeInt(n); for ((t, name) in marks) { writeLong(t * 10_000); writeByte(name.size); write(name) } })
            })
        })
        f.setLength(f.filePointer)
        if (at != old) { f.seek(old + 4); f.writeBytes("free") }
        f.fd.sync()
        true
    }

    /** Где в файле moov и сколько в нем байт; null - файл устроен иначе. Обрезан - исключение: место кончилось, а сборщик промолчал. */
    private fun moov(f: RandomAccessFile): Pair<Long, Long>? {
        var at = 0L; var found: Pair<Long, Long>? = null
        while (at + 8 <= f.length()) {
            f.seek(at); val size = f.readInt().toLong() and 0xFFFFFFFFL; val type = f.readInt()
            val n = if (size == 1L) f.readLong() else size
            if (n < 8) return null
            if (at + n > f.length()) throw IOException("файл обрезан")
            if (type == 0x6D6F6F76) { if (found != null || size < 8 || size > Int.MAX_VALUE) return null; found = at to size }
            at += n
        }
        if (found == null) throw IOException("файл не дописан")
        return found.takeIf { at == f.length() }
    }

    private class Box(val type: String, val from: Int, val to: Int)
    private fun boxes(b: ByteArray): List<Box>? {
        val out = ArrayList<Box>(); var at = 0; val i = ByteBuffer.wrap(b)
        while (at < b.size) {
            if (at + 8 > b.size) return null
            val n = i.getInt(at); if (n < 8 || n > b.size - at) return null
            out += Box(String(b, at + 4, 4, Charsets.ISO_8859_1), at, at + n); at += n
        }
        return out
    }

    /** До 255 байт, целыми знаками. */
    private fun cut(s: String): ByteArray {
        var n = 0; var i = 0
        while (i < s.length) { val c = s.codePointAt(i); n += if (c < 0x80) 1 else if (c < 0x800) 2 else if (c < 0x10000) 3 else 4; if (n > 255) break; i += Character.charCount(c) }
        return s.substring(0, i).toByteArray()
    }

    private fun bytes(f: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).f() }.toByteArray()
    private fun box(type: String, f: DataOutputStream.() -> Unit): ByteArray = bytes(f).let { b -> bytes { writeInt(b.size + 8); writeBytes(type); write(b) } }
    private fun item(name: String, kind: Int, b: ByteArray) = box(name) { write(box("data") { writeInt(kind); writeInt(0); write(b) }) }

    /** Дорожка [id] с названиями глав: их начала [from] и длины [sizes] в файле подряд с места [at]. Выключена: она для списка глав,
     * а не субтитры. [scale] - единица времени файла, [ms] - его длительность. */
    private fun chapterTrack(id: Int, scale: Int, ms: Long, from: List<Long>, sizes: List<Int>, at: Long) = box("trak") {
        val matrix = bytes { for (v in intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)) writeInt(v) }
        write(box("tkhd") { writeInt(0); writeLong(0); writeInt(id); writeInt(0); writeInt((ms * scale / 1000).toInt()); write(ByteArray(16)); write(matrix); writeLong(0) })
        write(box("mdia") {
            write(box("mdhd") { writeInt(0); writeLong(0); writeInt(1000); writeInt(ms.toInt()); writeShort(0x55C4); writeShort(0) })
            write(box("hdlr") { writeLong(0); writeBytes("text"); write(ByteArray(13)) })
            write(box("minf") {
                write(box("gmhd") {
                    write(box("gmin") { writeInt(0); writeShort(0x40); repeat(3) { writeShort(0x8000) }; writeInt(0) })
                    write(box("text") { write(matrix) })
                })
                write(box("dinf") { write(box("dref") { writeInt(0); writeInt(1); write(box("url ") { writeInt(1) }) }) })
                write(box("stbl") {
                    // TextSampleEntry: все нули, кроме флагов и шрифта 1 без имени
                    write(box("stsd") { writeInt(0); writeInt(1); write(box("text") { write(ByteArray(6)); writeShort(1); writeInt(1); write(ByteArray(18)); writeShort(1); write(ByteArray(6))
                        write(box("ftab") { writeShort(1); writeShort(1); writeByte(0) }) }) })
                    write(box("stts") { writeInt(0); writeInt(from.size); for (i in from.indices) { writeInt(1); writeInt(((from.getOrNull(i + 1) ?: ms) - if (i == 0) 0 else from[i]).toInt()) } })
                    write(box("stsc") { writeInt(0); writeInt(1); writeInt(1); writeInt(from.size); writeInt(1) })
                    write(box("stsz") { writeInt(0); writeInt(0); writeInt(sizes.size); sizes.forEach { writeInt(it) } })
                    if (at < 1L shl 31) write(box("stco") { writeInt(0); writeInt(1); writeInt(at.toInt()) }) else write(box("co64") { writeInt(0); writeInt(1); writeLong(at) })
                })
            })
        })
    }
}
