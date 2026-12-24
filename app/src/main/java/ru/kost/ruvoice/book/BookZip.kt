package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/**
 * Чтение zip своими силами: у ZipFile и ZipInputStream на Android 6 нет выбора кодировки имен, а битый архив они не открывают
 * вовсе. Записи берутся из центрального каталога, если его нет или он испорчен - обходом локальных заголовков.
 * Каждая запись читается отдельно, остальные не разжимаются. Из нескольких потоков можно.
 * Размеры в архиве врут, поэтому в память идет не больше четверти кучи ([read]), остальное потоком ([copy], [temp]). limit -
 * сколько распаковать на одну книгу, tmp - каталог временных файлов (по умолчанию системный).
 */
class BookZip internal constructor(private val file: BookBytes?, private val mem: ByteArray?, private val limit: Long, private val tmp: File?, private val own: File? = null) : Closeable {
    constructor(file: File, limit: Long = LIMIT, tmp: File? = null) : this(FileBytes(file), null, limit, tmp)
    constructor(bytes: ByteArray, limit: Long = LIMIT, tmp: File? = null) : this(null, bytes, limit, tmp)

    /** [size] - размер по каталогу, -1 не известен; верить ему нельзя. */
    class Entry internal constructor(val name: String, val size: Long, val encrypted: Boolean,
                                     internal val method: Int, internal val crc: Long, internal val packed: Long, internal val header: Long) {
        internal fun named(s: String) = Entry(s, size, encrypted, method, crc, packed, header)
    }

    companion object {
        /** Сколько можно разжать на одну книгу. */
        const val LIMIT = 300L shl 20
        /** Записей в архиве читаем не больше, остальные теряются с отметкой [damaged]. */
        private const val MAX = 65_000
        private val memory = Runtime.getRuntime().maxMemory() / 4
        private const val LOCAL = 0x04034b50L; private const val DIR = 0x02014b50L; private const val END = 0x06054b50L
        private const val END64 = 0x06064b50L; private const val LOCATOR = 0x07064b50L; private const val TAIL = 0x08074b50L
        private val methods = mapOf(1 to "Shrink", 6 to "Implode", 9 to "Deflate64", 12 to "BZip2", 14 to "LZMA", 93 to "Zstandard", 95 to "XZ", 98 to "PPMd")

        /** Содержимое .gz потоком, [input] закрывается. true - файл оборван или испорчен, в [to] то, что прочлось. */
        fun gunzip(input: InputStream, to: OutputStream, limit: Long = LIMIT): Boolean {
            var left = limit; val b = ByteArray(1 shl 16)
            (try { GZIPInputStream(input) } catch (e: IOException) { return true }).use { z ->
                while (true) {
                    checkStop(); val n = try { z.read(b) } catch (e: IOException) { return true }
                    if (n < 0) return false
                    left -= n; if (left < 0) throw tooBig(limit)
                    to.write(b, 0, n)
                }
            }
        }

        /** Начало имени времянок этого процесса: BookImageSource.cleanupStale убирает только чужие. */
        internal val MINE = "book" + java.lang.Long.toString(System.nanoTime(), 36) + "_"
        internal fun toTemp(dir: File?, f: (OutputStream) -> Unit): File = temp(MINE, ".fb2", dir).also { toFile(it, f) }
        internal fun temp(prefix: String, suffix: String, dir: File?): File = try { File.createTempFile(prefix, suffix, dir) } catch (e: IOException) { throw BookError(BookError.Reason.NO_SPACE, "temp", e) }

        /** Пишет файл, при любой ошибке удаляет его. Кончилось место на диске - NO_SPACE. */
        internal fun toFile(to: File, f: (OutputStream) -> Unit) = try { to.outputStream().use(f) } catch (e: Throwable) {
            val full = to.usableSpace < 1 shl 20 || e.message?.contains("ENOSPC") == true; to.delete()
            throw if (e is IOException) BookError(if (full) BookError.Reason.NO_SPACE else BookError.Reason.DAMAGED, "temp", e) else e
        }

        private fun tooBig(limit: Long) = BookError(BookError.Reason.TOO_BIG, "${limit shr 20}")
        private fun num(b: ByteArray, at: Int, n: Int): Long { var v = 0L; for (i in n - 1 downTo 0) v = v shl 8 or (b[at + i].toLong() and 255); return v }
    }

    /** Без второй копии массива, если размер угадан. Больше [max] байтов не берет. */
    private class Buffer(n: Int, val max: Long) : ByteArrayOutputStream(n) {
        fun done(): ByteArray = if (count == buf.size) buf else buf.copyOf(count)
        override fun write(b: ByteArray, off: Int, len: Int) { if (count + len > max) throw tooBig(max); super.write(b, off, len) }
    }

    /** Часть архива потеряна или не сошлась контрольная сумма прочитанного через [read] и [copy]. */
    @Volatile var damaged = false
        private set
    private var used = 0L; private val counted = HashSet<Entry>()
    internal val length: Long = mem?.size?.toLong() ?: file!!.length

    /** Почему запись не прочесть: пароль или незнакомое сжатие. null - читается. */
    fun problem(e: Entry): BookError? = if (e.encrypted) BookError(BookError.Reason.PASSWORD, "zip")
        else if (e.method != 0 && e.method != 8) BookError(BookError.Reason.UNSUPPORTED, "zip ${methods[e.method] ?: e.method}") else null

    // эти трое нужны уже при чтении списка записей, поэтому стоят раньше него
    private val found by lazy { scan().asReversed().associateBy { it.name } }
    /** Начало данных -> подпись с размерами после них. Один проход на архив. */
    private val tails by lazy {
        val m = HashMap<Long, Long>(); var p = next(0, TAIL); var n = 0
        while (p >= 0 && n++ < MAX * 5) { part(p, 16)?.let { t -> val from = p - num(t, 8, 4); if (from !in m) m[from] = p }; p = next(p + 4, TAIL) }
        m
    }
    /** Сколько еще байтов можно прочесть и разжать, вымеряя записи без размера: битых потоков бывает много. */
    private var work = minOf(1L shl 30, limit * 4)

    /** Файлы архива, без папок, в порядке каталога. Имена с "/", без NUL в конце. */
    val entries: List<Entry> = try {
        val (found, whole) = directory()
        val all = if (whole) found else { damaged = length > 0; scan().let { if (it.size >= found.size) it else found } }
        val seen = HashSet<String>(); val again = HashMap<String, Int>()
        // из записей с одним именем имя остается у последней: ее и дописывали поверх старой
        all.filter { !it.name.endsWith("/") }.asReversed().map { e ->
            if (seen.add(e.name)) return@map e
            val dot = e.name.lastIndexOf('.').let { if (it > e.name.lastIndexOf('/')) it else e.name.length }; var k = again[e.name] ?: 2
            while (!seen.add(e.name.take(dot) + " ($k)" + e.name.drop(dot))) k++
            again[e.name] = k + 1; e.named(e.name.take(dot) + " ($k)" + e.name.drop(dot))
        }.asReversed()
    } catch (e: Throwable) { close(); throw e }

    private val byName by lazy { entries.associateBy { Book.normalize(it.name) } }
    private val byLower by lazy { entries.associateBy { Book.normalize(it.name).lowercase() } }

    private val exact by lazy { entries.associateBy { it.name } }

    /** Проценты в самих именах: ссылку на "ch%201.xhtml" раскодировали, как велит стандарт, а запись зовут так же, как в ссылке. */
    private val byPlain by lazy { entries.filter { '%' in it.name }.associateBy { plain(it.name) } }
    private fun plain(name: String) = BookParser.urlDecode(Book.normalize(name)).lowercase()

    /** Запись по пути: точное имя ("a.txt" и "./a.txt" - разные записи), потом приведенное, потом без учета регистра, потом без процентов. */
    fun find(path: String): Entry? = exact[path] ?: Book.normalize(path).let { byName[it] ?: byLower[it.lowercase()] } ?: byPlain[plain(path)]

    /** Вся запись в памяти. Битый конец или сумма: отдает прочитанное и ставит [damaged]. [BookError]: пароль, чужое сжатие, TOO_BIG
     *  (запись больше четверти кучи или все прочитанные вместе больше limit). */
    @Synchronized fun read(e: Entry): ByteArray {
        val max = minOf(memory, if (e in counted) limit else limit - used)
        try {
            val out = buffer(e, max); unpack(e, out, Long.MAX_VALUE, true)
            if (counted.add(e)) used += out.size()
            return out.done()
        } catch (x: OutOfMemoryError) { throw tooBig(max) }
    }

    /** Не больше [max] первых байтов, для картинок и распознавания: в предел и в [damaged] не идет. null - запись не прочесть. */
    fun head(e: Entry, max: Int): ByteArray? = start(e, max)?.first
    /** То же, true - запись вся, а не ее начало. */
    internal fun start(e: Entry, max: Int): Pair<ByteArray, Boolean>? = try { buffer(e, max.toLong()).let { val r = unpack(e, it, max.toLong(), false); it.done() to r.whole } } catch (x: BookError) { null }

    /** Запись в поток, не больше limit. Возвращает число байтов. */
    fun copy(e: Entry, to: OutputStream): Long = unpack(e, to, limit + 1, true).size.also { if (it > limit) throw tooBig(limit) }

    /** Запись в новом временном файле, удаляет его тот, кто просил. Имя такое, что после смерти процесса его уберет BookImageSource.cleanupStale. */
    fun temp(e: Entry): File = toTemp(tmp) { copy(e, it) }

    /** Архив внутри архива, живет во временном файле до [close]. Предел у него свой. */
    fun nested(e: Entry): BookZip = temp(e).let { f -> try { BookZip(FileBytes(f), null, limit, tmp, f) } catch (x: Throwable) { f.delete(); throw x } }

    /** Не бросает: файл только читали, а тем, кто закрывает архивы по цепочке, надо дойти до конца. */
    override fun close() { try { file?.close() } catch (_: IOException) {}; own?.delete() }

    // ---------- данные ----------

    /** Читает до [len] байтов с места [pos], возвращает сколько вышло. */
    private fun at(pos: Long, b: ByteArray, off: Int = 0, len: Int = b.size): Int {
        if (pos < 0 || pos >= length) return 0
        val n = minOf(len.toLong(), length - pos).toInt()
        if (mem != null) { System.arraycopy(mem, pos.toInt(), b, off, n); return n }
        return file!!.read(pos, b, off, n)
    }
    private fun part(pos: Long, n: Int): ByteArray? = ByteArray(n).takeIf { at(pos, it) == n }

    private fun buffer(e: Entry, max: Long) = Buffer(minOf(if (e.size < 0) e.packed * 4 else e.size, e.packed * 1032 + 64, max, 1L shl 28).toInt().coerceAtLeast(32), max)

    /** Место данных записи; заголовок не там, где сказал каталог, - ищем обходом. -1 - нет нигде. */
    private fun data(e: Entry, mark: Boolean): Long {
        fun start(p: Long) = part(p, 30)?.takeIf { num(it, 0, 4) == LOCAL }?.let { p + 30 + num(it, 26, 2) + num(it, 28, 2) }
        start(e.header)?.let { return it }
        if (mark) damaged = true
        return found[e.name]?.let { start(it.header) } ?: -1
    }

    private fun unpack(e: Entry, to: OutputStream, max: Long, mark: Boolean): Run {
        problem(e)?.let { throw it }
        val from = data(e, mark); val crc = CRC32(); var n = 0L; var ok = from >= 0; var whole = false
        if (ok) ok = if (e.method == 8) inflate(from, e.packed, max) { b, k -> to.write(b, 0, k); crc.update(b, 0, k); n += k }.let { whole = it.whole; whole || n >= max }
        else {
            val b = ByteArray(1 shl 16); val want = minOf(e.packed, max)
            while (n < want) { checkStop(); val k = at(from + n, b, 0, minOf(b.size.toLong(), want - n).toInt()); if (k <= 0) break; to.write(b, 0, k); crc.update(b, 0, k); n += k }
            whole = n == e.packed; n == want
        }
        if (mark && n < max && (!ok || e.crc >= 0 && crc.value != e.crc)) damaged = true
        return Run(whole, 0, n)
    }

    /** [whole] - поток дошел до своего конца, [packed] и [size] - сколько прочитано и разжато. */
    private class Run(val whole: Boolean, val packed: Long, val size: Long)

    /** Разжимает до конца потока, порчи или [max] байтов. */
    private inline fun inflate(from: Long, packed: Long, max: Long, sink: (ByteArray, Int) -> Unit): Run {
        val z = Inflater(true); val src = ByteArray(1 shl 15); val out = ByteArray(1 shl 16); var p = from; val end = from + packed; var n = 0L; var last = false; var bad = false
        try {
            while (!bad && !z.finished() && n < max) {
                checkStop()
                if (z.needsInput()) {
                    val k = if (p < end) at(p, src, 0, minOf(src.size.toLong(), end - p).toInt()) else 0
                    if (k > 0) { z.setInput(src, 0, k); p += k }
                    else if (last) { bad = true; continue }
                    else { last = true; src[0] = 0; z.setInput(src, 0, 1) }   // старым zlib нужен лишний байт в конце
                }
                val k = try { z.inflate(out, 0, minOf(out.size.toLong(), max - n).toInt()) } catch (e: DataFormatException) { bad = true; continue }
                if (k > 0 && last && !z.finished()) bad = true   // поток оборван, это лишний байт превратился в знаки
                else if (k > 0) { sink(out, k); n += k } else if (z.needsDictionary()) bad = true
            }
            return Run(!bad && z.finished(), z.bytesRead, n)
        } finally { z.end() }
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
        val d = part(off + base, minOf(size, 1L shl 24).toInt()) ?: return none; var full = size > d.size
        val out = ArrayList<Entry>(); var p = 0
        while (p + 46 <= d.size && num(d, p, 4) == DIR) {
            if (out.size == MAX) { full = true; break }
            val n = num(d, p + 28, 2).toInt(); val x = num(d, p + 30, 2).toInt(); if (p + 46 + n + x > d.size) break
            out += entry(d, p + 46, n, x, num(d, p + 8, 2).toInt(), num(d, p + 10, 2).toInt(), num(d, p + 16, 4), num(d, p + 20, 4), num(d, p + 24, 4), num(d, p + 42, 4), base)
            p += 46 + n + x + num(d, p + 32, 2).toInt()
        }
        if (full) damaged = true   // записей больше предела
        return out to (full || out.size.toLong() and 0xFFFF == count and 0xFFFF)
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
    private fun oldName(raw: ByteArray): String {
        val b = raw.copyOf(raw.indexOfLast { it.toInt() != 0 } + 1)
        if (b.all { it >= 0 }) return String(b, Charsets.ISO_8859_1)
        val any = BookCharset.decode(b); if (any.charset == "UTF-8" && any.bad == 0) return any.text
        val dos = BookCharset.decode(b, forced = "IBM866").text
        // строчные буквы cp1251 в cp866 превращаются в "р-я", рамок там нет
        val abc = dos.filter { it.isLetter() && it > '\u007F' }
        return if (dos.any { it in '\u2500'..'\u259F' || it in "°∙·√¤■ЄєЇїЎў" } || abc.length >= 4 && any.charset == "windows-1251" && abc.all { it in 'р'..'я' || it in "ёЁ" }) any.text else dos
    }

    /** Обход локальных заголовков от начала файла: каталога нет, файл недокачан. */
    private fun scan(): List<Entry> {
        val out = ArrayList<Entry>(); var p = 0L; var tries = 0
        while (out.size < MAX && tries++ < MAX * 10) {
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
        tails[from]?.let { return it - from }
        if (method == 8 && work > 0) { val r = inflate(from, minOf(length - from, work), work) { _, _ -> }; work -= r.packed + r.size + 100; if (r.whole) return r.packed
            if (r.packed >= length - from) return length - from }   // файл кончился внутри записи: подписи дальше чужие, из вложенного архива
        if (method == 0) return length - from
        return (next(from, LOCAL, DIR).takeIf { it >= 0 } ?: length) - from
    }

    /** Ближайшая из подписей не раньше [from], -1 - нет. Куски растут: соседняя подпись обычно рядом. */
    private fun next(from: Long, sign: Long, other: Long = sign): Long {
        var b = ByteArray(512); var p = from
        while (p < length) {
            val n = at(p, b); if (n < 4) return -1
            for (i in 0..n - 4) if (b[i] == 'P'.code.toByte() && b[i + 1] == 'K'.code.toByte()) { val s = num(b, i, 4); if (s == sign || s == other) return p + i }
            p += n - 3; if (b.size < 1 shl 16) b = ByteArray(b.size * 4)
        }
        return -1
    }
}
