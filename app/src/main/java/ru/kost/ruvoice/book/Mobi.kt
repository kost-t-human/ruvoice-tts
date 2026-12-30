package ru.kost.ruvoice.book

import java.nio.charset.Charset

/** Словарь HUFF/CDIC: запись HUFF с таблицами кодов и записи CDIC с фразами, фраза сама бывает сжата тем же словарем. */
internal class Huff(records: List<ByteArray>, private val memoMax: Int = MEMO) {
    companion object {
        private const val DEPTH = 32; private const val PHRASE = 1 shl 16; const val MEMO = 4 shl 20
        private const val STEPS = 1 shl 18; private const val ALL_STEPS = 1L shl 27   // фраз на запись и на книгу: пустые фразы ветвятся без единой буквы

        /** [n] записей словаря с номера [at]. Сумма длин сверяется до чтения. */
        fun load(pdb: Pdb, at: Int, n: Int): Huff {
            if ((0 until n).sumOf { pdb.len(at + it).toLong() } > HUFF_MAX) throw BookError(BookError.Reason.DAMAGED, "HUFF размер")
            return Huff((0 until n).map { pdb.read(at + it) })
        }
    }
    private val quick = IntArray(256); private val low = LongArray(33); private val high = LongArray(33)
    private val cdic: List<ByteArray> = records.drop(1)
    private val count = IntArray(cdic.size)                     // фраз в каждой записи CDIC
    private val shift: Int
    private val done = HashMap<Int, ByteArray>(); private var memo = 0; private var steps = 0; private var allSteps = 0L
    private val busy = HashSet<Int>()

    init {
        val h = records[0]
        if (h.tag(0) != "HUFF" || cdic.isEmpty()) throw BookError(BookError.Reason.DAMAGED, "HUFF")
        val a = h.idx(8); val b = h.idx(12)
        if (a < 0 || b < 0 || a > h.size - 1024 || b > h.size - 256) throw BookError(BookError.Reason.DAMAGED, "HUFF")
        for (i in 0..255) quick[i] = h.u32(a + i * 4).toInt()
        for (len in 1..32) { low[len] = h.u32(b + (len - 1) * 8) shl (32 - len); high[len] = (h.u32(b + (len - 1) * 8 + 4) + 1 shl (32 - len)) - 1 }
        var left = cdic[0].idx(8); shift = cdic[0].idx(12)
        if (shift !in 1..16) throw BookError(BookError.Reason.DAMAGED, "CDIC")
        for ((i, c) in cdic.withIndex()) {
            if (c.tag(0) != "CDIC") throw BookError(BookError.Reason.DAMAGED, "CDIC")
            val k = minOf(1 shl shift, left, (c.size - 16) / 2).coerceAtLeast(0); left -= k
            count[i] = k
        }
    }

    /** false - запись испорчена, в [out] начало до ошибки. */
    fun unpack(d: ByteArray, out: Bytes): Boolean { steps = 0; return decode(d, 0, d.size, out, 0, out.n + PHRASE) }

    private fun decode(d: ByteArray, from: Int, to: Int, out: Bytes, depth: Int, max: Int): Boolean {
        val bits = (to - from) * 8; var pos = 0
        while (true) {
            var code = 0L   // 32 бита с места pos, за концом нули
            for (i in 0..4) { val p = from + (pos shr 3) + i; code = code shl 8 or (if (p < to) d[p].toLong() and 255 else 0) }
            code = code shr (8 - (pos and 7)) and 0xFFFFFFFFL
            val q = quick[(code shr 24).toInt()]; var len = q and 31
            if (len == 0) return pos >= bits
            var top = ((q.toLong() and 0xFFFFFFFFL ushr 8) + 1 shl (32 - len)) - 1
            if (q and 0x80 == 0) { while (len < 32 && code < low[len]) len++; top = high[len] }
            pos += len; if (pos > bits) return true   // хвост последнего байта
            val n = (top - code) shr (32 - len)
            if (n < 0 || n > Int.MAX_VALUE || !phrase(n.toInt(), out, depth, max)) return false
        }
    }

    private fun phrase(n: Int, out: Bytes, depth: Int, max: Int): Boolean {
        if (++steps > STEPS || ++allSteps > ALL_STEPS) return false
        done[n]?.let { if (out.n + it.size > max) return false; out.put(it, 0, it.size); return true }
        val c = cdic.getOrNull(n shr shift) ?: return false
        val k = n and (1 shl shift) - 1; if (k >= count[n shr shift]) return false
        val p = 16 + c.u16(16 + k * 2)
        val size = c.u16(p); val len = size and 0x7FFF
        if (p + 2 + len > c.size || out.n + len > max && size and 0x8000 != 0) return false
        if (size and 0x8000 != 0) { out.put(c, p + 2, len); return true }
        if (depth >= DEPTH || !busy.add(n)) return false
        val start = out.n; val ok = decode(c, p + 2, p + 2 + len, out, depth + 1, max)
        busy.remove(n)
        if (ok && !out.full && memo < memoMax) { done[n] = out.a.copyOfRange(start, out.n); memo += out.n - start + 80 }   // 80 - сама запись таблицы
        return ok
    }
}

/** Весь словарь. Больших примеров нет (в образцах до 13 КБ), восемь мегабайт это четверть предела текста: дальше словарь уже не сжимает. */
internal const val HUFF_MAX = 8 shl 20

internal fun ByteArray.tag(i: Int): String = if (i < 0 || i + 4 > size) "" else String(this, i, 4, Charsets.ISO_8859_1)

/** Указатель INDX: записи с именем и числами по номерам тегов. Нет или испорчен - пусто, оборван - сколько прочиталось. */
internal class Indx(pdb: Pdb, at: Int) {
    class Entry(val label: String, private val tags: Map<Int, IntArray>) { fun v(tag: Int, i: Int = 0): Int = tags[tag]?.getOrNull(i) ?: -1 }
    private class Rule(val tag: Int, val values: Int, val mask: Int, val end: Boolean)
    val entries = ArrayList<Entry>()
    private val strings = ArrayList<ByteArray>()
    private var left = pdb.bytes; private var weight = 0   // записи не длиннее файла, иначе они накладываются; чисел не больше, чем помещается в память

    init { val h = if (at > 0) pdb.read(at, REC) else ByteArray(0); if (h.tag(0) == "INDX") read(pdb, at, h) }

    private fun read(pdb: Pdb, at: Int, h: ByteArray) {
        val t = h.idx(4); if (h.tag(t) != "TAGX") return
        val flags = h.idx(t + 8); val end = minOf(h.size, t + h.idx(t + 4).coerceIn(12, 256)); if (flags !in 1..32) return
        val rules = (t + 12..end - 4 step 4).map { Rule(h.u8(it), h.u8(it + 1), h.u8(it + 2), h.u8(it + 3) == 1) }
        val parts = h.idx(24).coerceIn(0, pdb.size - at - 1)
        for (i in 1..h.idx(52).coerceIn(0, 64)) { val s = pdb.read(at + parts + i, REC); left -= s.size; if (left < 0) break; strings += s }
        for (i in 1..parts) {
            val d = pdb.read(at + i, REC); left -= d.size; if (left < 0 || d.tag(0) != "INDX") return
            val idxt = d.idx(20); if (d.tag(idxt) != "IDXT") return
            val n = d.idx(24).coerceIn(0, (d.size - idxt - 4) / 2)
            var last = 0
            for (k in 0 until n) {
                val from = d.u16(idxt + 4 + k * 2); val to = if (k + 1 < n) d.u16(idxt + 6 + k * 2) else idxt
                if (from < last || from >= to || to > d.size) continue
                last = to
                val label = minOf(from + 1 + d.u8(from), to)
                entries += Entry(String(d, from + 1, label - from - 1, Charsets.UTF_8), tags(d, label, to, flags, rules))
                if (entries.size >= MAX || weight > WEIGHT) return
            }
        }
    }

    private fun tags(d: ByteArray, from: Int, to: Int, flags: Int, rules: List<Rule>): Map<Int, IntArray> {
        var p = from + flags; var f = from; val m = HashMap<Int, IntArray>()
        fun num(): Int { var v = 0; var k = 0; while (p < to && k++ < 5) { val c = d[p++].toInt(); v = v shl 7 or (c and 127); if (c < 0) break }; return v }
        class Todo(val r: Rule, val count: Int, val bytes: Int)
        val todo = ArrayList<Todo>()
        for (r in rules) {
            if (r.end) { f++; continue }
            val v = d.u8(f) and r.mask; if (v == 0 || f >= to) continue
            // Все биты широкой маски: дальше записана длина значений в байтах, иначе в битах само количество.
            if (v == r.mask && Integer.bitCount(r.mask) > 1) todo += Todo(r, 0, num()) else todo += Todo(r, v shr Integer.numberOfTrailingZeros(r.mask), 0)
        }
        for (t in todo) {
            val stop = if (t.bytes > 0) minOf(to.toLong(), p.toLong() + t.bytes).toInt() else to; val limit = if (t.bytes > 0) 1024 else t.count * t.r.values
            val vs = ArrayList<Int>(); while (p < stop && vs.size < limit) vs += num()
            m[t.r.tag] = vs.toIntArray(); weight += vs.size + 1
        }
        return m
    }

    /** Строка CNCX по смещению. */
    fun string(off: Int, cs: Charset): String {
        val d = strings.getOrNull(off ushr 16) ?: return ""; var p = off and 0xFFFF; var n = 0; var k = 0
        while (p < d.size && k++ < 4) { val c = d[p++].toInt(); n = n shl 7 or (c and 127); if (c < 0) break }
        return if (p >= d.size) "" else String(d, p, minOf(n and 0xFFFFFFF, d.size - p, 2000), cs)
    }
    private companion object { const val REC = 1 shl 17; const val MAX = 100_000; const val WEIGHT = 1_000_000 }
}

/** Mobi6 и KF8: заголовок в записи [base], остальные номера считаются от нее. [images] - номер первой записи с картинкой. */
internal class MobiPart(private val pdb: Pdb, private val base: Int, images: Int? = null) {
    private val h = pdb.read(base, 1 shl 16)
    private val hlen = if (h.tag(16) == "MOBI") h.idx(20) else 0
    private fun field(at: Int): Int = if (at + 4 <= 16 + hlen) h.idx(at) else -1
    val version = field(36)
    val firstImage: Int = images ?: field(108).let { if (it > 0) base + it else pdb.size }
    private val exth: Map<Int, List<ByteArray>> = HashMap<Int, MutableList<ByteArray>>().also { m ->
        var p = 16 + hlen; if (field(128) and 0x40 == 0 || h.tag(p) != "EXTH") return@also
        val n = h.idx(p + 8); p += 12
        for (i in 0 until n) { val len = h.idx(p + 4); if (len < 8 || len > h.size - p) break; m.getOrPut(h.idx(p)) { ArrayList() } += h.copyOfRange(p + 8, p + len); p += len }
    }
    /** Номер записи с заголовком KF8 в комбинированном файле. */
    val kf8: Int? get() = exth[121]?.first()?.takeIf { it.size >= 4 }?.idx(0)
    private lateinit var cs: Charset
    private val shown = HashMap<Int, String?>(); private var svgLeft = PDB_TEXT_MAX; private var titlesLeft = HtmlOut.TITLES; private val wraps = HashMap<Int, String>()

    /** Пропала часть текста или порядка; пропали только картинки. */
    var lostText = false; private set
    private var lostPictures = false

    fun convert(): HtmlBook {
        if (h.size < 16) throw BookError(BookError.Reason.DAMAGED, "mobi")
        if (h.u16(12) != 0) throw BookError(BookError.Reason.DRM, "mobi")
        // Счетчик записей бывает испорчен: текст кончается там, где начинается первая запись не с текстом.
        val count = listOf(h.u16(8), pdb.size - 1 - base, field(80) - 1, firstImage - base - 1).filter { it > 0 }.minOrNull() ?: 0
        if (count < h.u16(8)) lostText = true
        val flags = if (version >= 5 && hlen >= 228) h.u16(242) else 0
        val packed = h.u16(0)
        val unpack: (ByteArray, Int, Bytes) -> Boolean = when (packed) {
            1 -> { d, n, out -> out.put(d, 0, n); true }
            2 -> ::palmDoc
            17480 -> huff().let { z -> { d, n, out -> z.unpack(if (n == d.size) d else d.copyOf(n), out) } }
            else -> throw BookError(BookError.Reason.UNSUPPORTED, "mobi $packed")
        }
        val t = pdb.text(base + 1, count, h.u16(10)) { d, out -> trim(d, flags).let { it >= 0 && unpack(d, it, out) } }
        if (t.n > 4 && t.b.tag(0) == "%MOP") throw BookError(BookError.Reason.UNSUPPORTED, "azw4")   // внутри pdf
        cs = charset(field(28), t)
        val r = if (version >= 8) kf8(t) else mobi6(t)
        if (t.damaged || r.cut) lostText = true
        if (r.empty) throw BookError(if (lostText) BookError.Reason.DAMAGED else BookError.Reason.EMPTY, "mobi")
        val (title, author) = fields()
        return HtmlBook(r.html, title, author, ex(524).firstOrNull() ?: langs[field(92) and 255] ?: "",
            cover(), lostText || lostPictures, r.toc)
    }

    private fun ex(n: Int) = exth[n]?.map { HtmlOut.label(String(it, cs)) }?.filter { it.isNotEmpty() } ?: emptyList()
    private fun fullName(): ByteArray { val at = h.idx(84); val n = h.idx(88); return if (at in 0..h.size && n in 0..h.size - at) h.copyOfRange(at, at + n) else ByteArray(0) }
    private fun fields() = (ex(503).firstOrNull() ?: String(fullName(), cs).trim()).ifEmpty { String(pdb.name, cs).trim() } to ex(100).joinToString(", ")
    /** Название и автор без текста книги: кодировка по ним же. */
    fun names(): Pair<String, String> {
        val b = (exth[503].orEmpty() + exth[100].orEmpty() + fullName() + pdb.name).fold(ByteArray(0)) { a, x -> a + x + 32 }
        cs = charset(field(28), PdbText(b, b.size, false)); return fields()
    }

    /** Пункты NCX. Тысячи пунктов могут вести на одну длинную строку, поэтому у названий общий предел. */
    private fun points(ncx: Indx, at: (Indx.Entry) -> Int): List<TocPos> = ncx.entries.mapNotNull { e ->
        val title = if (e.v(3) < 0 || titlesLeft <= 0) "" else HtmlOut.label(ncx.string(e.v(3), cs)).take(HtmlOut.TITLE)
        titlesLeft -= title.length + HtmlOut.ENTRY
        if (title.isEmpty()) null else TocPos(title, at(e), maxOf(0, e.v(4)))
    }

    private fun mobi6(t: PdbText): HtmlCleaner.Result {
        val ncx = Indx(pdb, field(244).let { if (it > 0) base + it else -1 })
        val toc = points(ncx) { it.v(1) }
        val guide = String(t.b, 0, minOf(t.n, 1 shl 16), Charsets.ISO_8859_1).let { s -> refRe.findAll(s).map { Tag(it.value) }.firstOrNull { it["type"]?.lowercase() == "toc" } }
        return HtmlCleaner(t.b, t.n, { a, b -> String(t.b, a, b - a, cs) }, { it["filepos"]?.toIntOrNull() ?: -1 }, { picture((it["recindex"] ?: it["hirecindex"] ?: it["lowrecindex"])?.toIntOrNull()) }, toc, guide?.get("filepos")?.toIntOrNull() ?: -1).run()
    }

    /** Начало потока [i] из FDST: 0 - текст, остальные css и svg. Таблицы нет - текст кончается последним
     *  куском, а без кусков последним `</html>`. */
    private fun flows(t: PdbText, skels: List<Indx.Entry>, frags: List<Indx.Entry>): List<IntRange> {
        val d = field(192).let { if (it > 0) pdb.read(base + it, 1 shl 20) else ByteArray(0) }; val at = d.idx(4)
        val list = if (d.tag(0) != "FDST" || at < 12) emptyList() else (0 until d.idx(8).coerceIn(0, maxOf(0, (d.size - at) / 8))).map { d.idx(at + it * 8) until d.idx(at + it * 8 + 4) }
        val end = skels.sumOf { it.v(6, 1).toLong() } + frags.sumOf { it.v(6, 1).toLong() }
        if (list.isNotEmpty() && list[0].first == 0 && list[0].last + 1 >= maxOf(1, end) && list.all { it.first in 0..t.n && it.last in it.first - 1 until t.n }) return list
        if (end in 1..t.n) return listOf(0 until end.toInt())
        var e = t.n - 7; while (e > 0 && !(t.b[e] == '<'.code.toByte() && t.b[e + 1] == '/'.code.toByte() && t.b.tag(e + 2).lowercase() == "html")) e--
        return listOf(0 until if (e > 0) e + 7 else t.n)
    }

    /** Текст KF8 лежит кусками: заготовка файла, следом ее содержимое. Ссылки и оглавление считают места в уже собранных файлах. */
    private fun kf8(t: PdbText): HtmlCleaner.Result {
        fun index(at: Int) = Indx(pdb, field(at).let { if (it > 0) base + it else -1 })
        val frags = index(248).entries; val all = index(252).entries; val flows = flows(t, all, frags); val n = flows[0].last + 1
        val skels = all.filter { it.v(6) in 0 until n && it.v(6, 1) in 0..n - it.v(6) }
        val b = if (skels.isEmpty() || frags.isEmpty()) t.b else assemble(t.b, n, skels, frags) ?: t.b.also { lostText = true }
        fun place(fid: Int, off: Int): Int = frags.getOrNull(fid)?.label?.toIntOrNull()?.let { if (off < 0 || it > n - off) -1 else it + off } ?: -1
        val ncx = index(244)
        val toc = points(ncx) { if (it.v(6) >= 0) place(it.v(6), it.v(6, 1)) else it.v(1) }
        val guide = index(260).entries.firstOrNull { it.label.lowercase() == "toc" }?.let { place(it.v(6), it.v(6, 1)) } ?: -1
        return HtmlCleaner(b, n, { x, y -> String(b, x, y - x, cs) }, { tag ->
            posRe.find(tag["href"] ?: "")?.let { m -> place(m.groupValues[1].toIntOrNull(32) ?: -1, m.groupValues[2].toIntOrNull(32) ?: -1) } ?: -1
        }, { tag -> embed(tag["src"] ?: tag["href"] ?: "", t.b, flows) }, toc, guide, skels.map { it.v(6) }).run()
    }

    private fun assemble(raw: ByteArray, n: Int, skels: List<Indx.Entry>, frags: List<Indx.Entry>): ByteArray? {
        val out = ByteArray(n); System.arraycopy(raw, 0, out, 0, n); var f = 0; var moved = 0L
        for (s in skels) {
            val start = s.v(6); var from = start + s.v(6, 1); var size = s.v(6, 1)   // [size] - сколько файла уже собрано
            for (k in 0 until s.v(1)) {
                val e = frags.getOrNull(f++) ?: return out.also { lostText = true }
                var at = (e.label.toIntOrNull() ?: return null) - start; val len = e.v(6, 1)
                if (at !in 0..size || len < 0 || len > n - from || start + size != from) return null
                at = outside(out, start, at, size)
                moved += size - at + len; if (moved > 1L shl 28) return null   // весь текст до 32 МБ, хвосты заготовок сотни байт
                // Место вставки в середине уже собранного: хвост отодвигается, кусок встает перед ним.
                System.arraycopy(out, start + at, out, start + at + len, size - at); System.arraycopy(raw, from, out, start + at, len)
                size += len; from += len
            }
        }
        return out
    }

    /** Место внутри тега сдвигается за его конец: у некоторых файлов kindlegen номер попадает в середину тега. */
    private fun outside(b: ByteArray, start: Int, at: Int, size: Int): Int {
        var i = start + at - 1; val low = maxOf(start, i - 2000)
        while (i >= low && b[i] != '<'.code.toByte() && b[i] != '>'.code.toByte()) i--
        if (i < low || b[i] == '>'.code.toByte()) return at
        i = start + at; while (i < minOf(start + size, start + at + 2000)) if (b[i++] == '>'.code.toByte()) return i - start
        return at
    }

    /** kindle:embed это номер картинки, kindle:flow - svg в одном из потоков, почти всегда обертка вокруг картинки. */
    private fun embed(src: String, raw: ByteArray, flows: List<IntRange>): String? {
        embedRe.find(src)?.let { return picture(it.groupValues[1].toIntOrNull(32)) }
        val k = flowRe.find(src)?.groupValues?.get(1)?.toIntOrNull(32) ?: return ""; val f = flows.getOrNull(k) ?: return ""
        return wraps.getOrPut(k) { svgLeft -= minOf(f.last + 1 - f.first, 1 shl 16); if (svgLeft < 0) "" else embedRe.find(String(raw, f.first, minOf(f.last + 1 - f.first, 1 shl 16), Charsets.ISO_8859_1))?.let { picture(it.groupValues[1].toIntOrNull(32)) } ?: "" }
    }

    /** Ключ картинки номер [n] (с единицы); "" - записи нет или такой тип не показать: остается описание. null - это шрифт, звук или видео. */
    private fun picture(n: Int?): String? {
        if (n == null) return ""
        val i = if (n < 1 || n > pdb.size - firstImage) -1 else firstImage + n - 1
        if (pdb.len(i) == 0) { lostPictures = true; return "" }
        if (i !in shown) shown[i] = pdb.read(i, 16).let { if (isImage(it, 0)) "rec$i" else if (it.tag(0) in media) null else "" }
        return shown[i]
    }

    /** Ключ обложки, работает и без [convert]. */
    fun cover(): String? = (exth[201]?.first()?.takeIf { it.size >= 4 }?.idx(0)?.takeIf { it >= 0 }?.plus(1) ?: exth[129]?.first()?.let { embedRe.find(String(it, Charsets.ISO_8859_1)) }?.groupValues?.get(1)?.toIntOrNull(32))
        ?.takeIf { pdb.len(firstImage + it - 1) > 0 }?.let(::picture)?.takeIf { it.isNotEmpty() }

    /** Первая крупная картинка: записи с ними стоят подряд, как в книге. */
    fun first(): String? = (firstImage until minOf(pdb.size, firstImage + BookParser.FIRST)).firstOrNull { i -> pdb.len(i) > 0 && pdb.read(i, ImageHead.LIMIT).let { isImage(it, 0) && BookParser.large(it) } }?.let { "rec$it" }

    private fun huff(): Huff {
        val at = field(112); val n = field(116)
        if (at <= 0 || n < 2 || n > 1024) throw BookError(BookError.Reason.DAMAGED, "HUFF")
        return Huff.load(pdb, base + at, n)
    }

    /** Длина записи без хвостов (-1 - хвост длиннее записи): в них указатели Kindle и конец буквы, которая начата в этой записи и целиком есть в следующей. */
    private fun trim(d: ByteArray, flags: Int): Int {
        var n = d.size; var f = flags shr 1
        while (f != 0) {
            if (f and 1 != 0) { var v = 0; for (i in maxOf(0, n - 4) until n) { val c = d.u8(i); if (c and 128 != 0) v = 0; v = v shl 7 or (c and 127) }; n -= v; if (n < 0) return -1 }
            f = f shr 1
        }
        return if (flags and 1 != 0 && n > 0) maxOf(-1, n - (d.u8(n - 1) and 3) - 1) else n
    }

    /** В русских prc под кодом 1252 лежит 1251. Байты от C0 там идут целыми словами: три и больше подряд это 93 % русских букв и ни одной
     *  в девяти книгах на семи западных языках. Правило соседних пар здесь не годится: в португальском "ção" пары у трети таких букв. */
    private fun charset(code: Int, t: PdbText): Charset {
        var high = 0; var row = 0; var rows = 0; var bad = 0; var i = 0
        while (i < t.n) {
            val c = t.b[i].toInt() and 255
            if (c >= 0xC0) { high++; if (++row == 3) rows += 3 else if (row > 3) rows++ } else row = 0
            if (code == 65001 && c >= 128) {
                val k = when { c in 0xC2..0xDF -> 1; c in 0xE0..0xEF -> 2; c in 0xF0..0xF4 -> 3; else -> 0 }
                var j = 1; while (j <= k && i + j < t.n && t.b[i + j].toInt() and 0xC0 == 0x80) j++
                if (k == 0 || j <= k) bad++ else i += k
            }
            i++
        }
        val single = if (rows * 10L > high * 3L) "windows-1251" else "windows-1252"
        return when {
            code == 65001 -> if (bad * 10 > high) Charset.forName(single) else Charsets.UTF_8
            code == 1252 || code <= 0 -> Charset.forName(single)
            code == 65002 -> throw BookError(BookError.Reason.UNSUPPORTED, "mobi UTF-16")
            else -> try { Charset.forName("windows-$code") } catch (e: IllegalArgumentException) { Charset.forName(single) }
        }
    }

    companion object {
        private val refRe = Regex("<reference\\b[^<>]*>", RegexOption.IGNORE_CASE)
        private val embedRe = Regex("kindle:embed:([0-9A-Va-v]{1,6})")
        private val flowRe = Regex("kindle:flow:([0-9A-Va-v]{1,6})\\?mime=image/")
        private val posRe = Regex("kindle:pos:fid:([0-9A-Va-v]{1,6}):off:([0-9A-Va-v]{1,10})")
        private val langs = mapOf(25 to "ru", 34 to "uk", 35 to "be", 9 to "en", 7 to "de", 12 to "fr", 10 to "es", 16 to "it", 21 to "pl", 2 to "bg")

        /** Книга целиком: из комбинированного файла берется KF8, а если она не читается, то mobi6. */
        fun read(pdb: Pdb): HtmlBook {
            val old = MobiPart(pdb, 0); val at = old.kf8?.takeIf { it > 1 && old.version < 8 && pdb.read(it - 1, 8).contentEquals("BOUNDARY".toByteArray()) } ?: return old.convert()
            val part = MobiPart(pdb, at, old.firstImage); val new = try { part.convert() } catch (e: BookError) { null } catch (e: RuntimeException) { null }
            if (new != null && !part.lostText) return new
            val first = try { old.convert() } catch (e: BookError) { return new ?: throw e } catch (e: RuntimeException) { return new ?: throw e }
            return if (new != null && old.lostText && new.html.length > first.html.length) new else first
        }

        private val media = setOf("FONT", "AUDI", "VIDE", "RESC", "SRCS", "DATP", "FDST", "FLIS", "FCIS", "INDX", "PAGE", "CMET", "CONT", "BOUN")
    }
}
