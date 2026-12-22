package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Контейнер PalmDB: записи читаются из файла по одной. Смещения сверяются с размером файла: битая запись пустая или короче. */
internal class Pdb(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    private val starts: LongArray
    /** Тип и создатель: "BOOKMOBI", "TEXtREAd", "zTXTGPlm". */
    val type: String
    val name: ByteArray
    val size get() = starts.size - 1
    val bytes: Long get() = starts.last()

    init {
        try {
            val end = raf.length(); val head = ByteArray(minOf(78, end).toInt()); raf.readFully(head)
            val sig = String(head, Charsets.ISO_8859_1)
            // Первые 32 байта PalmDB это название книги: "CONTACT" не KFX.
            if (sig.drop(60).take(8) !in known) for ((s, f) in foreign) if (sig.startsWith(s)) throw BookError(if (f == "KFX DRM") BookError.Reason.DRM else BookError.Reason.UNSUPPORTED, f)
            if (head.size < 78) throw BookError(BookError.Reason.DAMAGED, "pdb")
            type = sig.substring(60, 68); name = head.copyOf(32).let { it.copyOf(it.indexOf(0).let { z -> if (z < 0) 32 else z }) }
            val n = head.u16(76); val table = ByteArray(minOf(n * 8L, end - 78).toInt()); raf.readFully(table)
            starts = LongArray(table.size / 8 + 1) { if (it * 8 + 4 <= table.size) minOf(table.u32(it * 8), end) else end }
        } catch (e: Throwable) { raf.close(); throw e }
    }

    fun len(i: Int): Int = if (i !in 0 until size) 0 else (starts[i + 1] - starts[i]).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    /** Начало записи, не длиннее [max]; нет записи - пустой массив. */
    fun read(i: Int, max: Int = Int.MAX_VALUE): ByteArray {
        val b = ByteArray(minOf(len(i), max)); if (b.isEmpty()) return b
        raf.seek(starts[i]); raf.readFully(b)
        return b
    }

    override fun close() = raf.close()

    private companion object {
        val known = setOf("BOOKMOBI", "TEXtREAd", "zTXTGPlm")
        val foreign = listOf("ITOLITLS" to "LIT", "TPZ" to "Topaz", "CONT" to "KFX", "\u00EADRMION" to "KFX DRM")
    }
}

internal fun ByteArray.u8(i: Int): Int = if (i in indices) this[i].toInt() and 255 else 0
internal fun ByteArray.u16(i: Int): Int = u8(i) shl 8 or u8(i + 1)
internal fun ByteArray.u32(i: Int): Long = u16(i).toLong() shl 16 or u16(i + 2).toLong()
/** Число без знака, которое не помещается в Int, становится -1: в mobi так записано "нет". */
internal fun ByteArray.idx(i: Int): Int = u32(i).let { if (it > Int.MAX_VALUE) -1 else it.toInt() }

/** Растущий массив байтов без копии в конце. Больше [max] байт он не берет ни в текст, ни в память: лишнее отброшено, [full] поднят. */
internal class Bytes(private val max: Int = PDB_TEXT_MAX) {
    var a = ByteArray(minOf(1 shl 16, max)); private set
    var n = 0; private set
    var full = false; private set
    private fun grow(need: Int) { if (need > a.size) a = a.copyOf(maxOf(need.toLong(), minOf(a.size * 2L, max.toLong())).toInt()) }
    fun put(v: Int) { if (n >= max) { full = true; return }; grow(n + 1); a[n++] = v.toByte() }
    fun put(b: ByteArray, from: Int, len: Int) { val k = minOf(len, max - n); if (k < len) full = true; grow(n + k); System.arraycopy(b, from, a, n, k); n += k }
    fun cut(size: Int) { n = size }
}

/** Сжатие PalmDoc. false - запись испорчена, в [out] то, что было до ошибки. */
internal fun palmDoc(d: ByteArray, len: Int, out: Bytes): Boolean {
    val start = out.n; var i = 0
    while (i < len) {
        val c = d[i++].toInt() and 255
        when {
            c == 0 || c in 9..0x7F -> out.put(c)
            c <= 8 -> { val k = minOf(c, len - i); out.put(d, i, k); i += k; if (k < c) return false }
            c >= 0xC0 -> { out.put(' '.code); out.put(c xor 0x80) }
            i >= len -> return false
            else -> {
                val v = c shl 8 or (d[i++].toInt() and 255); val back = v shr 3 and 0x7FF
                if (back == 0 || back > out.n - start) return false
                repeat((v and 7) + 3) { out.put(out.a[out.n - back].toInt()) }
            }
        }
    }
    return true
}

/** Текст книги подряд. */
internal class PdbText(val b: ByteArray, val n: Int, val damaged: Boolean)

internal const val PDB_TEXT_MAX = 32 shl 20   // "Война и мир" с разметкой это 6 МБ
internal const val PICTURE_MAX = 32 shl 20
private const val RECORD_MAX = 1 shl 20

/** Записи [from]..[from]+[count]-1 через [unpack]. Место испорченной записи добивается пробелами до [step]: ссылки mobi считают байты текста.
 *  Больше байт, чем есть в файле, записи занять не могут: иначе таблица испорчена и одно место читалось бы тысячи раз. */
internal fun Pdb.text(from: Int, count: Int, step: Int, max: Int = PDB_TEXT_MAX, unpack: (ByteArray, Bytes) -> Boolean): PdbText {
    val out = Bytes(max); var damaged = false; var left = bytes
    for (i in from until from + count) {
        if (out.full || left < 0) break
        val start = out.n; val d = read(i, RECORD_MAX); left -= d.size
        if (d.isNotEmpty() && unpack(d, out)) continue
        damaged = true; left -= step
        if (step in 1..16384 && i < size) while (out.n - start < step && !out.full) out.put(' '.code)
    }
    return PdbText(out.a, out.n, damaged || out.full || left < 0)
}

/** Записи zTXT после нулевой это один поток zlib. */
internal fun Pdb.zText(max: Int = PDB_TEXT_MAX): PdbText {
    val out = Bytes(max); val z = Inflater(); val buf = ByteArray(1 shl 16); var damaged = false
    try {
        for (i in 1..minOf(read(0, 32).u16(2), size - 1)) {
            if (out.full || z.finished()) break
            z.setInput(read(i, RECORD_MAX))
            while (!out.full) { val k = z.inflate(buf); if (k == 0) break; out.put(buf, 0, k) }
            if (z.needsDictionary()) break
        }
        damaged = !z.finished()
    } catch (e: DataFormatException) { damaged = true } finally { z.end() }
    return PdbText(out.a, out.n, damaged || out.full)
}

/**
 * Все книги в контейнере PalmDB: mobi, prc, azw, azw3 ([MobiPart]), PalmDoc и zTXT. Кодировка PalmDoc и zTXT в файле не записана, ее
 * решает [decode]: сюда подключается общий определитель кодировки. Ключ картинки "rec12" это номер записи.
 */
internal class PdbBook(file: File, private val decode: (ByteArray) -> String = Book::decode) : HtmlConverter {
    private val lazyPdb = lazy(LazyThreadSafetyMode.NONE) { Pdb(file) }

    override fun convert(): HtmlBook = try {
        val pdb = lazyPdb.value
        when (pdb.type) {
            "BOOKMOBI" -> MobiPart.read(pdb)
            "TEXtREAd" -> if (pdb.read(0, 20).tag(16) == "MOBI") MobiPart.read(pdb) else palm(pdb)
            "zTXTGPlm" -> plain(pdb, pdb.zText())
            else -> throw BookError(BookError.Reason.UNSUPPORTED, names[pdb.type] ?: if (pdb.type.all { it in ' '..'~' }) "pdb ${pdb.type}" else "")
        }
    } catch (e: IOException) { throw BookError(BookError.Reason.DAMAGED, "pdb", e) } catch (e: RuntimeException) { throw BookError(BookError.Reason.DAMAGED, "pdb", e) }

    override fun image(key: String): ByteArray? = try {
        key.removePrefix("rec").takeIf { it != key }?.toIntOrNull()?.takeIf { it > 0 }?.let { i -> val pdb = lazyPdb.value; if (pdb.len(i) < PICTURE_MAX && MobiPart.isPicture(pdb.read(i, 16))) pdb.read(i) else null }
    } catch (e: IOException) { null } catch (e: BookError) { null } catch (e: RuntimeException) { null }
    override fun close() { if (lazyPdb.isInitialized()) lazyPdb.value.close() }

    private fun palm(pdb: Pdb): HtmlBook {
        val h = pdb.read(0, 256); val packed = h.u16(0)
        if (packed != 1 && packed != 2) throw BookError(if (h.size < 16) BookError.Reason.DAMAGED else BookError.Reason.UNSUPPORTED, "PalmDoc $packed")
        val t = pdb.text(1, h.u16(8), 0) { d, out -> if (packed == 2) palmDoc(d, d.size, out) else { out.put(d, 0, d.size); true } }
        // 1 и 2 здесь бывают и местом закладки, поэтому шифр подтверждает сам текст.
        if (h.u16(12) in 1..2 && noise(t)) throw BookError(BookError.Reason.DRM, "PalmDoc")
        return plain(pdb, t)
    }

    /** Больше 2 % управляющих знаков: это не текст. */
    private fun noise(t: PdbText): Boolean { val k = minOf(t.n, 4096); return (0 until k).count { t.b[it] in 0..31 && t.b[it] !in 9..13 } * 50 > k }

    private fun plain(pdb: Pdb, t: PdbText): HtmlBook {
        // ponytail: копия только ради decode(ByteArray), текст pdb невелик
        var b = if (t.n == t.b.size) t.b else t.b.copyOf(t.n); val s = decode(b); val name = decode(pdb.name).trim()
        val r = if (looksHtml(b, b.size)) {
            // Ссылки считают байты исходника: знак строки с однобайтной кодировкой это байт, UTF-8 режется как есть.
            val dec: (Int, Int) -> String = if (s.length == b.size) { x, y -> s.substring(x, y) } else { if ('\uFFFD' in String(b, Charsets.UTF_8)) b = s.toByteArray(); { x, y -> String(b, x, y - x, Charsets.UTF_8) } }
            HtmlCleaner(b, b.size, dec, { it["filepos"]?.toIntOrNull() ?: -1 }, { "" }).run()
        } else {
            val out = HtmlOut(s.length); var cut = false; val lines = ArrayList<String>(); var blank = 0
            // Пустых строк подряд хватит двух, а полмиллиона строк это десять "Войн и миров".
            for (l in s.lineSequence()) { blank = if (l.isBlank()) blank + 1 else 0; if (blank > 2) continue; if (lines.size >= LINES) { cut = true; break }; lines += l }
            try { for (p in BookParser.txtJoin(lines)) { out.para("p"); out.text(p.replace("&", "&amp;")); out.endPara() } } catch (e: HtmlLimit) { cut = true }
            HtmlCleaner.Result(out.finish(), "", cut, out.chars == 0)
        }
        if (r.empty) throw BookError(if (t.damaged) BookError.Reason.DAMAGED else BookError.Reason.EMPTY, "pdb")
        return HtmlBook(r.html, name, damaged = t.damaged || r.cut, toc = r.toc)
    }

    private companion object {
        const val LINES = 500_000
        val names = mapOf("DataPlkr" to "Plucker", "PNRdPPrs" to "eReader", "PNPdPPrs" to "eReader", "SDocSilX" to "iSilo", "ToGoToGo" to "iSilo")
    }
}
