package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/**
 * Чтение zip своими силами: у ZipFile и ZipInputStream на Android 6 нет выбора кодировки имен, а битый архив они не открывают
 * вовсе. Записи берутся из центрального каталога, если его нет или он испорчен - обходом локальных заголовков.
 * Каждая запись читается отдельно, остальные не разжимаются. Из нескольких потоков можно.
 */
class BookZip private constructor(private val file: RandomAccessFile?, private val mem: ByteArray?, private val limit: Long) : Closeable {
    constructor(file: File, limit: Long = LIMIT) : this(RandomAccessFile(file, "r"), null, limit)
    constructor(bytes: ByteArray, limit: Long = LIMIT) : this(null, bytes, limit)

    /** [size] - размер по каталогу, -1 не известен; верить ему нельзя. */
    class Entry internal constructor(val name: String, val size: Long, val encrypted: Boolean,
                                     internal val method: Int, internal val crc: Long, internal val packed: Long, internal val header: Long)

    class Unpacked(val bytes: ByteArray, val damaged: Boolean)

    companion object {
        /** Сколько всего можно разжать через [read] из одного архива. */
        const val LIMIT = 300L shl 20
        private const val LOCAL = 0x04034b50L; private const val DIR = 0x02014b50L; private const val END = 0x06054b50L
        private const val END64 = 0x06064b50L; private const val LOCATOR = 0x07064b50L; private const val TAIL = 0x08074b50L
        private val methods = mapOf(1 to "Shrink", 6 to "Implode", 9 to "Deflate64", 12 to "BZip2", 14 to "LZMA", 93 to "Zstandard", 95 to "XZ", 98 to "PPMd")

        /** Содержимое .gz; оборванный файл отдает прочитанное. */
        fun gunzip(input: InputStream, limit: Long = LIMIT): Unpacked {
            val out = Buffer(1 shl 16); var bad = false
            try {
                GZIPInputStream(input).use { z -> val b = ByteArray(1 shl 16); while (true) { val n = z.read(b); if (n < 0) break; if (out.size() + n > limit) throw tooBig(limit); out.write(b, 0, n) } }
            } catch (e: IOException) { bad = true }
            return Unpacked(out.done(), bad)
        }

        private fun tooBig(limit: Long) = BookError(BookError.Reason.DAMAGED, "после распаковки больше ${limit shr 20} МБ")
        private fun num(b: ByteArray, at: Int, n: Int): Long { var v = 0L; for (i in n - 1 downTo 0) v = v shl 8 or (b[at + i].toLong() and 255); return v }
    }

    /** Без второй копии массива, если размер угадан. */
    private class Buffer(n: Int) : ByteArrayOutputStream(n) { fun done(): ByteArray = if (count == buf.size) buf else buf.copyOf(count) }

    /** Часть архива потеряна или не сошлась контрольная сумма прочитанного через [read] и [copy]. */
    @Volatile var damaged = false
        private set
    private var used = 0L
    private val length: Long = mem?.size?.toLong() ?: file!!.length()

    /** Почему запись не прочесть: пароль или незнакомое сжатие. null - читается. */
    fun problem(e: Entry): BookError? = if (e.encrypted) BookError(BookError.Reason.PASSWORD, "zip")
        else if (e.method != 0 && e.method != 8) BookError(BookError.Reason.UNSUPPORTED, "zip ${methods[e.method] ?: e.method}") else null

    /** Файлы архива, без папок, в порядке каталога. Имена с "/", без NUL в конце. */
    val entries: List<Entry> = try {
        val (found, whole) = directory()
        val all = if (whole) found else { damaged = length > 0; scan().let { if (it.size >= found.size) it else found } }
        all.filter { !it.name.endsWith("/") }
    } catch (e: Throwable) { file?.close(); throw e }

    private val byName by lazy { entries.associateBy { Book.normalize(it.name) } }
    private val byLower by lazy { entries.associateBy { Book.normalize(it.name).lowercase() } }

    /** Запись по пути, при промахе без учета регистра. */
    fun find(path: String): Entry? = Book.normalize(path).let { byName[it] ?: byLower[it.lowercase()] }

    /** Вся запись. Битый конец или сумма: отдает прочитанное и ставит [damaged]. [BookError]: пароль, чужое сжатие, предел размера. */
    @Synchronized fun read(e: Entry): ByteArray {
        val left = limit - used; val out = buffer(e, left)
        if (unpack(e, out, left + 1, true) > left) throw tooBig(limit)
        used += out.size()
        return out.done()
    }

    /** Не больше [max] первых байтов, для картинок и распознавания: в предел и в [damaged] не идет. null - запись не прочесть. */
    fun head(e: Entry, max: Int): ByteArray? = try { buffer(e, max.toLong()).also { unpack(e, it, max.toLong(), false) }.done() } catch (x: BookError) { null }

    /** Запись в поток (большой fb2 во временный файл), не больше [limit]. Возвращает число байтов. */
    fun copy(e: Entry, to: OutputStream): Long = unpack(e, to, limit + 1, true).also { if (it > limit) throw tooBig(limit) }

    /** Архив внутри архива, целиком в памяти. Предел размера общий. */
    fun nested(e: Entry): BookZip = BookZip(read(e), limit - used)

    override fun close() { file?.close() }

    // ---------- данные ----------

    /** Читает до [len] байтов с места [pos], возвращает сколько вышло. */
    private fun at(pos: Long, b: ByteArray, off: Int = 0, len: Int = b.size): Int {
        if (pos < 0 || pos >= length) return 0
        val n = minOf(len.toLong(), length - pos).toInt()
        if (mem != null) { System.arraycopy(mem, pos.toInt(), b, off, n); return n }
        synchronized(file!!) { file.seek(pos); var k = 0; while (k < n) { val r = file.read(b, off + k, n - k); if (r < 0) break; k += r }; return k }
    }
    private fun part(pos: Long, n: Int): ByteArray? = ByteArray(n).takeIf { at(pos, it) == n }

    private fun buffer(e: Entry, max: Long) = Buffer(minOf(if (e.size < 0) e.packed * 4 else e.size, e.packed * 1032 + 64, max, 1L shl 28).toInt().coerceAtLeast(32))

    /** Место данных записи; заголовок не там, где сказал каталог, - ищем обходом. -1 - нет нигде. */
    private fun data(e: Entry, mark: Boolean): Long {
        fun start(p: Long) = part(p, 30)?.takeIf { num(it, 0, 4) == LOCAL }?.let { p + 30 + num(it, 26, 2) + num(it, 28, 2) }
        start(e.header)?.let { return it }
        if (mark) damaged = true
        return found.firstOrNull { it.name == e.name }?.let { start(it.header) } ?: -1
    }
    private val found by lazy { scan() }

    private fun unpack(e: Entry, to: OutputStream, max: Long, mark: Boolean): Long {
        problem(e)?.let { throw it }
        val from = data(e, mark); val crc = CRC32(); var n = 0L; var ok = from >= 0
        if (ok) ok = if (e.method == 8) inflate(from, e.packed, max) { b, k -> to.write(b, 0, k); crc.update(b, 0, k); n += k } >= 0
        else {
            val b = ByteArray(1 shl 16); val want = minOf(e.packed, max)
            while (n < want) { val k = at(from + n, b, 0, minOf(b.size.toLong(), want - n).toInt()); if (k <= 0) break; to.write(b, 0, k); crc.update(b, 0, k); n += k }
            n == want
        }
        if (mark && n < max && (!ok || e.crc >= 0 && crc.value != e.crc)) damaged = true
        return n
    }

    /** Сколько сжатых байтов прочитано до конца потока или до [max] разжатых, -1 - поток битый или оборван. */
    private inline fun inflate(from: Long, packed: Long, max: Long, sink: (ByteArray, Int) -> Unit): Long {
        val z = Inflater(true); val src = ByteArray(1 shl 15); val out = ByteArray(1 shl 16); var p = from; val end = from + packed; var n = 0L; var last = false
        try {
            while (!z.finished() && n < max) {
                if (z.needsInput()) {
                    val k = if (p < end) at(p, src, 0, minOf(src.size.toLong(), end - p).toInt()) else 0
                    if (k > 0) { z.setInput(src, 0, k); p += k }
                    else if (last) return -1
                    else { last = true; src[0] = 0; z.setInput(src, 0, 1) }   // старым zlib нужен лишний байт в конце
                }
                val k = z.inflate(out, 0, minOf(out.size.toLong(), max - n).toInt())
                if (k > 0 && last && !z.finished()) return -1   // поток оборван, это лишний байт превратился в знаки
                if (k > 0) { sink(out, k); n += k } else if (z.needsDictionary()) return -1
            }
            return z.bytesRead
        } catch (e: DataFormatException) { return -1 } finally { z.end() }
    }

    // ---------- список записей ----------

    /** Каталог в конце файла. false - его нет или он оборван. */
    private fun directory(): Pair<List<Entry>, Boolean> {
        val none = emptyList<Entry>() to false
        val tail = ByteArray(minOf(length, 1L shl 17).toInt()); if (at(length - tail.size, tail) != tail.size) return none
        var i = tail.size - 22
        while (i >= 0 && !(tail[i] == 'P'.code.toByte() && num(tail, i, 4) == END && i + 22 + num(tail, i + 20, 2) <= tail.size)) i--
        if (i < 0) return none
        var end = length - tail.size + i; var count = num(tail, i + 10, 2); var size = num(tail, i + 12, 4); var off = num(tail, i + 16, 4)
        if (count == 0xFFFFL || size == 0xFFFFFFFFL || off == 0xFFFFFFFFL) part(end - 20, 20)?.takeIf { num(it, 0, 4) == LOCATOR }?.let { l ->
            for (p in listOf(num(l, 8, 8), end - 76)) { val x = part(p, 56) ?: continue; if (num(x, 0, 4) == END64) { end = p; count = num(x, 32, 8); size = num(x, 40, 8); off = num(x, 48, 8); break } }
        }
        if (count == 0L) return emptyList<Entry>() to (length < 1000)
        if (size !in 46..minOf(length, 1L shl 26)) return none
        // перед архивом мусор или самораспаковщик: все смещения сдвинуты
        val base = longArrayOf(end - size - off, 0).firstOrNull { part(off + it, 4)?.let { s -> num(s, 0, 4) } == DIR } ?: return none
        // запись раньше начала каталога: это каталог вложенного архива, а свой потерян
        if (base > 0 && next(0, LOCAL) in 0 until base) return none
        val d = part(off + base, size.toInt()) ?: return none
        val out = ArrayList<Entry>(); var p = 0
        while (p + 46 <= d.size && num(d, p, 4) == DIR) {
            val n = num(d, p + 28, 2).toInt(); val x = num(d, p + 30, 2).toInt(); if (p + 46 + n + x > d.size) break
            out += entry(d, p + 46, n, x, num(d, p + 8, 2).toInt(), num(d, p + 10, 2).toInt(), num(d, p + 16, 4), num(d, p + 20, 4), num(d, p + 24, 4), num(d, p + 42, 4), base)
            p += 46 + n + x + num(d, p + 32, 2).toInt()
        }
        return out to (out.size.toLong() and 0xFFFF == count and 0xFFFF)
    }

    /** Имя в [b] с места [at], за ним дополнительные поля. */
    private fun entry(b: ByteArray, at: Int, n: Int, x: Int, flags: Int, method: Int, crc: Long, packed: Long, size: Long, header: Long, base: Long): Entry {
        var pk = packed; var sz = size; var hd = header; val raw = b.copyOfRange(at, at + n); var name: String? = null; var p = at + n
        while (p + 4 <= at + n + x) {
            val id = num(b, p, 2).toInt(); val len = num(b, p + 2, 2).toInt(); p += 4; if (p + len > at + n + x) break
            if (id == 1) {
                var q = p; fun next() = if (q + 8 <= p + len) num(b, q, 8).also { q += 8 } else -1L
                if (sz == 0xFFFFFFFFL) sz = next(); if (pk == 0xFFFFFFFFL) pk = next(); if (hd == 0xFFFFFFFFL) hd = next()
            }
            // имя в UTF-8 рядом со старым; сумма сверяет, что старое с тех пор не меняли
            if (id == 0x7075 && len > 5 && b[p].toInt() == 1 && num(b, p + 1, 4) == CRC32().also { it.update(raw) }.value) name = String(b, p + 5, len - 5, Charsets.UTF_8)
            p += len
        }
        val at0 = if (hd < 0) length else hd + base
        return Entry(clean(if (flags and 0x800 != 0) String(raw, Charsets.UTF_8) else name ?: oldName(raw)), sz, flags and 1 != 0 || method == 99, method, crc, pk.coerceIn(0, length), at0)
    }

    private fun clean(s: String) = s.trimEnd('\u0000').replace('\\', '/')

    /** Имя без отметки о кодировке: UTF-8, если байты складываются, иначе cp866; рамки таблицы в имени - значит, это cp1251 или koi8. */
    private fun oldName(b: ByteArray): String {
        if (b.all { it >= 0 }) return String(b, Charsets.ISO_8859_1)
        val any = BookCharset.decode(b); if (any.charset == "UTF-8" && any.bad == 0) return any.text
        val dos = BookCharset.decode(b, forced = "IBM866").text
        return if (dos.any { it in '\u2500'..'\u259F' }) any.text else dos
    }

    /** Обход локальных заголовков от начала файла: каталога нет, файл недокачан. */
    private fun scan(): List<Entry> {
        val out = ArrayList<Entry>(); var p = 0L
        while (true) {
            p = next(p, LOCAL); if (p < 0) break
            val h = part(p, 30) ?: break; val n = num(h, 26, 2).toInt(); val x = num(h, 28, 2).toInt(); val flags = num(h, 6, 2).toInt(); val method = num(h, 8, 2).toInt()
            if (n == 0 || n > 4096 || method > 99) { p += 4; continue }
            val b = part(p + 30, n + x) ?: break; val from = p + 30 + n + x
            var e = entry(b, 0, n, x, flags, method, num(h, 14, 4), num(h, 18, 4), num(h, 22, 4), p, 0)
            if (flags and 8 != 0 && e.packed == 0L) { val k = measure(from, method); e = Entry(e.name, -1, e.encrypted, method, -1, k, p) }
            out += e; p = from + minOf(e.packed, length - from).coerceAtLeast(0)
        }
        return out
    }

    /** Длина данных записи, размеры которой стоят после нее. */
    private fun measure(from: Long, method: Int): Long {
        if (method == 8) inflate(from, length - from, Long.MAX_VALUE) { _, _ -> }.let { if (it >= 0) return it }
        var p = from
        while (true) {
            p = next(p, TAIL); if (p < 0) break
            val t = part(p, 16) ?: break; if (num(t, 8, 4) == p - from) return p - from
            p += 4
        }
        if (method == 0) return length - from
        val stop = listOf(next(from, LOCAL), next(from, DIR)).filter { it >= 0 }.minOrNull() ?: length
        return stop - from
    }

    /** Ближайшая подпись не раньше [from], -1 - нет. */
    private fun next(from: Long, sign: Long): Long {
        val b = ByteArray(1 shl 16); var p = from; val c = ByteArray(4) { (sign ushr 8 * it).toByte() }
        while (p < length) {
            val n = at(p, b); if (n < 4) return -1
            for (i in 0..n - 4) if (b[i] == c[0] && b[i + 1] == c[1] && b[i + 2] == c[2] && b[i + 3] == c[3]) return p + i
            p += n - 3
        }
        return -1
    }
}
