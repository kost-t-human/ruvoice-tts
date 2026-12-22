package ru.kost.ruvoice.book

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/** Контейнер CFB (OLE2): в нем лежат doc и запароленный docx. Потоки читаются с диска кусками. */
internal class Cfb(file: File) : Closeable {
    companion object {
        fun isCfb(file: File): Boolean = file.inputStream().use { i -> ByteArray(8).let { i.read(it) == 8 && it.contentEquals(MAGIC) } }
        private val MAGIC = intArrayOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1).map { it.toByte() }.toByteArray()
        private const val MINI = 64
        private const val CUTOFF = 4096L
        /** Больше этого служебных таблиц и каталога не бывает: таблица секторов файла в 1 ГБ занимает 8 МБ. */
        private const val META = 16 shl 20
    }
    private val f = RandomAccessFile(file, "r"); private val fileSize = f.length()
    var damaged = false; private set
    private val sector: Int
    /** Сколько секторов есть в файле на самом деле: номера от нуля до этого числа. */
    private val total: Int
    private val fat: IntArray; private val miniFat: IntArray
    private class Entry(val start: Int, val size: Long)
    private val root = HashMap<String, Entry>()
    private val mini: Stream?

    init {
        val h = ByteArray(512); f.seek(0); val got = f.read(h)
        sector = if (got == 512 && le(h, 30, 2) == 12) 4096 else 512
        total = ((fileSize + sector - 1) / sector - 1).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        // Таблица секторов: 109 номеров в заголовке, дальше цепочка DIFAT. Номеров нужно не больше, чем хватает на секторы файла.
        val fatSectors = ArrayList<Int>(); val need = total / (sector / 4) + 1
        fun fat(s: Int) { if (s >= 0 && fatSectors.size < need) fatSectors += s }
        for (i in 0 until 109) fat(le(h, 76 + i * 4, 4))
        var d = le(h, 68, 4); val difat = java.util.BitSet()
        while (d >= 0) {
            if (d >= total || difat.get(d)) { damaged = true; break }
            difat.set(d); val b = sectors(intArrayOf(d))
            for (i in 0 until sector / 4 - 1) fat(le(b, i * 4, 4))
            d = le(b, sector - 4, 4)
        }
        fat = ints(sectors(fatSectors.toIntArray()))
        miniFat = ints(sectors(chain(le(h, 60, 4), fat)))
        val dir = sectors(chain(le(h, 48, 4), fat)); val count = dir.size / 128
        fun entry(i: Int) = Entry(le(dir, i * 128 + 116, 4), le(dir, i * 128 + 120, 4).toLong() and 0xFFFFFFFFL)
        mini = if (count > 0) entry(0).let { e -> Stream(chain(e.start, fat), minOf(e.size, fileSize)) } else null
        // Только корень: у вложенных документов (ObjectPool) такие же имена потоков.
        val todo = ArrayList<Int>(); val seen = HashSet<Int>()
        if (count > 0) todo += le(dir, 76, 4)
        while (todo.isNotEmpty()) {
            val i = todo.removeAt(todo.size - 1); if (i !in 0 until count || !seen.add(i)) continue
            val o = i * 128
            root.getOrPut(String(dir, o, (le(dir, o + 64, 2) - 2).coerceIn(0, 62), Charsets.UTF_16LE).lowercase()) { entry(i) }
            todo += le(dir, o + 68, 4); todo += le(dir, o + 72, 4)
        }
    }

    fun has(name: String) = name.lowercase() in root

    fun stream(name: String): Stream? {
        val e = root[name.lowercase()] ?: return null
        if (e.size >= CUTOFF) return Stream(chain(e.start, fat), e.size)
        // Мелкий поток лежит внутри общего потока корня блоками по 64 байта.
        val m = mini ?: return null; val out = ByteArray(e.size.toInt()); var p = 0
        for (s in chain(e.start, miniFat, miniFat.size)) { if (p >= out.size) break; val n = minOf(MINI, out.size - p); m.read(s.toLong() * MINI, out, p, n); p += n }
        return Stream(IntArray(0), e.size, out)
    }

    /** Цепочка секторов с [start]. Повтор и номер, которого нет в файле, обрывают ее: длиннее самого файла она не станет. */
    private fun chain(start: Int, t: IntArray, max: Int = total): IntArray {
        var out = IntArray(16); var n = 0; var s = start; val seen = java.util.BitSet()
        while (s in t.indices && s < max && !seen.get(s)) { seen.set(s); if (n == out.size) out = out.copyOf(n * 2); out[n++] = s; s = t[s] }
        if (s >= 0) damaged = true
        return out.copyOf(n)
    }

    /** Секторы подряд; место сектора, которого нет в обрезанном файле, заполнено FF ("нет продолжения"). */
    private fun sectors(list: IntArray): ByteArray {
        val n = minOf(list.size, META / sector); if (n < list.size) damaged = true
        val out = ByteArray(n * sector) { -1 }
        for (i in 0 until n) if (raw((list[i] + 1L) * sector, out, i * sector, sector) < sector) damaged = true
        return out
    }

    private fun raw(pos: Long, b: ByteArray, off: Int, len: Int): Int {
        if (pos >= fileSize) return 0
        f.seek(pos); var n = 0
        while (n < len) { val k = f.read(b, off + n, len - n); if (k < 0) break; n += k }
        return n
    }

    override fun close() = f.close()

    /** Поток по цепочке секторов либо целиком в [mem]. Чего нет в файле, читается нулями. */
    inner class Stream(private val chain: IntArray, val size: Long, private val mem: ByteArray? = null) {
        fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
            if (pos < 0 || pos >= size) return 0
            val want = minOf(len.toLong(), size - pos).toInt()
            if (mem != null) { System.arraycopy(mem, pos.toInt(), b, off, want); return want }
            var n = 0
            while (n < want) {
                val p = pos + n; val i = (p / sector).toInt(); val o = (p % sector).toInt()
                if (i >= chain.size) { damaged = true; break }
                var run = sector; var j = i   // соседние секторы читаются одним куском
                while (run - o < want - n && j + 1 < chain.size && chain[j + 1] == chain[j] + 1) { run += sector; j++ }
                val k = minOf(run - o, want - n)
                if (raw((chain[i] + 1L) * sector + o, b, off + n, k) < k) { damaged = true; break }
                n += k
            }
            return n
        }
        /** Кусок не больше остатка потока: битая длина в файле не выделит память. */
        fun bytes(pos: Long, len: Long): ByteArray {
            if (pos < 0 || len <= 0 || pos >= size) return ByteArray(0)
            val b = ByteArray(minOf(len, size - pos, fileSize).toInt()); val n = read(pos, b, 0, b.size)
            return if (n == b.size) b else b.copyOf(n)
        }
    }
}

/** Целое little endian из [n] байт, за краем массива нули. */
internal fun le(b: ByteArray, at: Int, n: Int): Int {
    var r = 0
    for (i in 0 until n) if (at + i in b.indices) r = r or ((b[at + i].toInt() and 255) shl (8 * i))
    return r
}

private fun ints(b: ByteArray) = IntArray(b.size / 4) { le(b, it * 4, 4) }
