package ru.kost.ruvoice.book

import java.io.File

/**
 * Word 97-2003 (doc). По спецификации MS-DOC: текст собирается из таблицы кусков, оформление лежит страницами по 512 байт и читается
 * с диска по мере надобности. Заголовки по встроенным стилям и уровню структуры, номера списков, таблицы, сноски, надписи, картинки PNG,
 * JPEG и BMP с описанием. Не читаются удаленное, коды полей, примечания, колонтитулы, скрытый текст.
 * Word 6/95 устроен иначе - отказ UNSUPPORTED.
 * ponytail: правки быстрого сохранения, записанные только в таблице кусков (prm), не учтены; символы Symbol пропадают.
 */
internal class Doc(private val file: File) : HtmlConverter {
    private val cfb: Cfb? = if (Cfb.isCfb(file)) Cfb(file) else null
    private var word: Cfb.Stream? = null; private var table: Cfb.Stream? = null
    private val data: Cfb.Stream? by lazy { cfb?.stream("Data") }
    private val budget = Budget(); private val out = HtmlWriter(budget)
    private var fib = ByteArray(0)

    override fun close() { cfb?.close() }

    override fun convert(): HtmlBook {
        val c = cfb ?: throw BookError(BookError.Reason.DAMAGED, "doc")
        if (c.has("EncryptedPackage")) throw BookError(BookError.Reason.UNSUPPORTED, "docx")   // это docx под паролем, не doc
        val w = c.stream("WordDocument") ?: throw BookError(if (c.damaged) BookError.Reason.DAMAGED else BookError.Reason.UNSUPPORTED, "cfb")
        word = w; fib = w.bytes(0, 0x400)
        val magic = le(fib, 0, 2); val flags = le(fib, 10, 2)
        if (magic ushr 8 != 0xA5 && magic ushr 8 != 0xA6) throw BookError(BookError.Reason.DAMAGED, "doc")
        if (flags and 0x100 != 0) throw BookError(BookError.Reason.PASSWORD, "doc")
        if (magic != 0xA5EC || le(fib, 2, 2) < 193) throw BookError(BookError.Reason.UNSUPPORTED, "Word 6/95")
        val t = c.stream(if (flags and 0x200 != 0) "1Table" else "0Table") ?: throw BookError(BookError.Reason.DAMAGED, "doc")
        table = t
        var limit = false
        try {
            pieces(); chpx = Bte(0xFA); papx = Bte(0x102); styles(); lists(); shapes(); notes()
            walk(0, ccp(0)); leftovers()
        } catch (e: OfficeLimit) { limit = true }
        val (title, author) = summary()
        return out.finish(title, author, "", limit || c.damaged)
    }

    /** Кусок таблицы по паре (смещение, длина) из заголовка файла. Больше 16 МБ ни одна из таблиц не бывает. */
    private fun fc(at: Int): ByteArray = table!!.bytes(le(fib, at, 4).toLong(), le(fib, at + 4, 4).coerceAtMost(16 shl 20).toLong())
    /** Длины частей текста: 0 тело, 1 сноски, 2 колонтитулы, 3 макросы, 4 примечания, 5 концевые, 6 надписи. */
    private fun ccp(i: Int) = le(fib, 0x4C + i * 4, 4).coerceAtLeast(0)
    private fun part(i: Int) = (0 until i).sumOf { ccp(it) }

    // ---------- текст ----------

    private class Piece(val cp: Int, val end: Int, val fc: Long, val wide: Boolean)
    private var text: List<Piece> = emptyList()

    private fun pieces() {
        val clx = fc(0x1A2); var i = 0
        while (i < clx.size && clx[i].toInt() == 1) i += 3 + le(clx, i + 1, 2)
        if (i >= clx.size || clx[i].toInt() != 2) throw BookError(BookError.Reason.DAMAGED, "doc")
        val p = i + 5; val n = (minOf(le(clx, i + 1, 4), clx.size - p) - 4) / 12
        val list = ArrayList<Piece>(); var last = 0
        for (k in 0 until n) {
            val a = le(clx, p + k * 4, 4); val b = le(clx, p + k * 4 + 4, 4); val f = le(clx, p + (n + 1) * 4 + k * 8 + 2, 4)
            if (a < last || b <= a) continue
            last = b; val narrow = f and 0x40000000 != 0; val at = (f and 0x3FFFFFFF).toLong()
            budget.mem(20); list += Piece(a, b, if (narrow) at / 2 else at, !narrow)
        }
        text = list
    }

    /** Место знака в потоке WordDocument. */
    private fun fcOf(cp: Int): Long? {
        val i = text.binarySearch { p -> if (p.end <= cp) -1 else if (p.cp > cp) 1 else 0 }
        return if (i < 0) null else text[i].let { it.fc + (cp - it.cp).toLong() * if (it.wide) 2 else 1 }
    }

    // ---------- свойства ----------

    /** Оформление отрезков файла: fkp это страница 512 байт с границами отрезков и свойствами каждого. */
    private inner class Bte(at: Int) {
        private val b = fc(at); private val n = maxOf(0, (b.size - 4) / 8); private var page = -1; private var p = ByteArray(512)
        /** Граница, до которой действует последний ответ [find]. */
        var end = 0L
        /** Номер отрезка на странице или -1. */
        fun find(fc: Long): Int {
            end = Long.MAX_VALUE
            var lo = 0; var hi = n - 1; var k = -1
            while (lo <= hi) { val m = (lo + hi) ushr 1; if (u(b, m * 4) <= fc) { k = m; lo = m + 1 } else hi = m - 1 }
            if (k < 0 || fc >= u(b, n * 4)) { end = if (k < 0 && n > 0) u(b, 0) else Long.MAX_VALUE; return -1 }
            val pn = le(b, (n + 1) * 4 + k * 4, 4) and 0x3FFFFF
            if (pn != page) { p = word!!.bytes(pn * 512L, 512).copyOf(512); page = pn }
            for (i in 0 until runs()) if (fc < u(p, i * 4 + 4)) { if (fc < u(p, i * 4)) { end = u(p, i * 4); return -1 }; end = u(p, i * 4 + 4); return i }
            end = u(b, (k + 1) * 4); return -1
        }
        /** Свойства знаков отрезка [i]. */
        fun chp(i: Int): IntArray? { val o = (p[(runs() + 1) * 4 + i].toInt() and 255) * 2; return if (o == 0) null else intArrayOf(o + 1, p[o].toInt() and 255) }
        /** Свойства абзаца: начало и длина, первые два байта - номер стиля. */
        fun pap(i: Int): IntArray? {
            val o = (p[((runs() + 1) * 4 + i * 13).coerceAtMost(510)].toInt() and 255) * 2; if (o == 0 || o > 508) return null
            val cb = p[o].toInt() and 255
            return if (cb == 0) intArrayOf(o + 2, (p[o + 1].toInt() and 255) * 2) else intArrayOf(o + 1, cb * 2 - 1)
        }
        val bytes get() = p
        /** Число отрезков. Больше 101 на странице не помещается, другое число - порча. */
        private fun runs() = (p[511].toInt() and 255).coerceAtMost(101)
        private fun u(b: ByteArray, at: Int) = le(b, at, 4).toLong() and 0xFFFFFFFFL
    }
    private lateinit var chpx: Bte; private lateinit var papx: Bte

    private class Chp { var style = -1; var bold: Int? = null; var italic: Int? = null; var hidden: Int? = null; var deleted = false; var vert = 0; var special = false; var pic = -1; var data = false; var ole = false }
    private class Pap(var style: Int) { var table = false; var rowEnd = false; var outline: Int? = null; var ilvl: Int? = null; var ilfo: Int? = null; var drop = false }

    /** Перебор свойств: код и место значения. Длина значения записана в самом коде. */
    private inline fun sprms(b: ByteArray, from: Int, len: Int, f: (Int, Int) -> Unit) {
        var i = from; val end = minOf(b.size, from + len)
        while (i + 2 < end) {
            val op = le(b, i, 2); i += 2
            val n = when (op ushr 13) { 0, 1 -> 1; 2, 4, 5 -> 2; 3 -> 4; 7 -> 3
                else -> if (op == 0xD608) le(b, i, 2) + 1 else if (op == 0xC615 && b[i].toInt() and 255 == 255) return else (b[i].toInt() and 255) + 1 }
            if (i + n > end) return
            f(op, i); i += n
        }
    }

    private fun chp(b: ByteArray, from: Int, len: Int) = Chp().also { c ->
        sprms(b, from, len) { op, i ->
            val v = b[i].toInt() and 255
            when (op) {
                0x4A30 -> c.style = le(b, i, 2); 0x0835 -> c.bold = v; 0x0836 -> c.italic = v; 0x083C -> c.hidden = v; 0x0800 -> c.deleted = v != 0
                0x2A48 -> c.vert = when (v) { 1 -> HtmlWriter.SUP; 2 -> HtmlWriter.SUB; else -> 0 }
                0x0855 -> c.special = v != 0; 0x6A03 -> c.pic = le(b, i, 4); 0x0806 -> c.data = v != 0; 0x080A -> c.ole = v != 0
            }
        }
    }

    private fun pap(b: ByteArray, from: Int, len: Int, p: Pap, far: Boolean = true) {
        sprms(b, from, len) { op, i ->
            val v = b[i].toInt() and 255
            when (op) {
                0x4600 -> p.style = le(b, i, 2); 0x2416 -> p.table = v != 0; 0x2417 -> p.rowEnd = v != 0
                0x2640 -> p.outline = v; 0x260A -> p.ilvl = v; 0x460B -> p.ilfo = le(b, i, 2); 0x442C -> p.drop = v and 7 != 0
                // Длинные свойства (таблица из многих колонок) лежат отдельно в потоке Data.
                0x6646, 0x6645 -> if (far) data?.let { d -> val at = le(b, i, 4).toLong(); val n = le(d.bytes(at, 2), 0, 2); val g = d.bytes(at + 2, n.toLong()); budget.work(20 + g.size / 16); pap(g, 0, g.size, p, false) }
            }
        }
    }

    private fun chpAt(fc: Long): Chp { val i = chpx.find(fc); return (if (i < 0) null else chpx.chp(i))?.let { (o, n) -> chp(chpx.bytes, o, n) } ?: Chp() }
    private fun papAt(fc: Long): Pap {
        val i = papx.find(fc); val (o, n) = (if (i < 0) null else papx.pap(i)) ?: return Pap(0)
        return Pap(le(papx.bytes, o, 2)).also { pap(papx.bytes, o + 2, n - 2, it) }
    }

    /** Свойства абзаца с места [cp] в куске [k]. Их хранит знак конца абзаца, а он бывает в другом куске: вставленный текст лежит
     *  в файле рядом с чужими абзацами. Абзац из сотен кусков - это сломанная таблица абзацев, искать дальше незачем. */
    private fun papOf(k: Int, cp: Int): Pap {
        var fc = text[k].let { it.fc + (cp - it.cp).toLong() * if (it.wide) 2 else 1 }
        for (i in k until minOf(text.size, k + 500)) {
            val p = text[i]; if (i > k) { fc = p.fc; budget.work(20) }
            val r = papAt(fc); if (papx.end <= p.fc + (p.end - p.cp).toLong() * if (p.wide) 2 else 1) return r
        }
        return papAt(text[k].fc)
    }

    // ---------- стили ----------

    private class St(val sti: Int, val base: Int, val chp: Chp, val pap: Pap)
    private var sheet: List<St?> = emptyList()

    private fun styles() {
        val b = fc(0xA2); val head = le(b, 0, 2); val count = le(b, 2, 2); val fixed = le(b, 4, 2); var i = 2 + head
        val list = ArrayList<St?>()
        while (list.size < count && i + 2 <= b.size) {
            val cb = le(b, i, 2); val s = i + 2; i = s + cb
            if (cb < 10 || i > b.size) { list += null; continue }
            val kind = le(b, s + 2, 2) and 15; val n = le(b, s + 4, 2) and 15
            // После постоянной части имя в UTF-16 с длиной и нулем, за ним свойства: у абзацного стиля абзац и знаки, у знакового знаки.
            var u = s + fixed; u += 2 + le(b, u, 2) * 2 + 2; if ((u - s) % 2 != 0) u++
            var c = Chp(); val p = Pap(0)
            for (k in 0 until n) {
                val len = le(b, u, 2); if (u + 2 + len > i) break
                if (kind == 1 && k == 0) pap(b, u + 4, len - 2, p) else if (kind == 1 && k == 1 || kind == 2 && k == 0) c = chp(b, u + 2, len)
                u += 2 + len; if ((u - s) % 2 != 0) u++
            }
            list += St(le(b, s, 2) and 0xFFF, le(b, s + 2, 2) ushr 4, c, p)
        }
        sheet = list
    }

    private inline fun <T : Any> find(style: Int, f: (St) -> T?): T? {
        var k = style; var guard = 0
        while (guard++ < 30) { val s = sheet.getOrNull(k) ?: return null; f(s)?.let { return it }; k = s.base }
        return null
    }

    /** Встроенные заголовки имеют постоянные номера 1-9 ("Название" - 62) на любом языке. */
    private fun level(p: Pap): Int {
        fun lv(o: Int) = if (o in 0..8) o + 1 else 0
        return p.outline?.let(::lv) ?: find(p.style) { s -> s.pap.outline?.let(::lv) ?: if (s.sti in 1..9) s.sti else if (s.sti == 62) 1 else null } ?: 0
    }

    /** 0 и 1 - нет и да, 0x80 и 0x81 - как в стиле и наоборот. */
    private fun flag(c: Chp, para: Int, f: (Chp) -> Int?): Boolean {
        fun st(k: Int): Boolean = find(k) { s -> f(s.chp)?.let { if (it and 0x80 != 0) null else it != 0 } } ?: false
        val base = if (c.style >= 0 && c.style != 10 && find(c.style) { s -> f(s.chp) } != null) st(c.style) else st(para)
        return when (val v = f(c)) { null, 0x80 -> base; 0x81 -> !base; else -> v != 0 }
    }

    // ---------- списки ----------

    private class Over(val lsid: Int) { val starts = HashMap<Int, Int>(); val levels = HashMap<Int, ListLevel>() }
    private val listLevels = HashMap<Int, HashMap<Int, ListLevel>>(); private var overs: List<Over> = emptyList(); private val counters = HashMap<Int, ListCounter>()

    private fun lists() {
        // Уровни лежат сразу за перечнем списков, длина перечня в заголовке файла их не считает.
        val at = le(fib, 0x2E2, 4).toLong(); if (le(fib, 0x2E6, 4) <= 0) return
        val b = table!!.bytes(at, 4L shl 20); val n = le(b, 0, 2); var i = 2 + n * 28
        for (k in 0 until n) {
            val o = 2 + k * 28; if (o + 28 > b.size) break
            val simple = le(b, o + 26, 1) and 1 != 0; val m = listLevels.getOrPut(le(b, o, 4)) { HashMap() }
            for (l in 0 until if (simple) 1 else 9) i = lvl(b, i) { m[l] = it } ?: return
        }
        if (le(fib, 0x2EE, 4) <= 0) return
        val f = table!!.bytes(le(fib, 0x2EA, 4).toLong(), 4L shl 20); val c = le(f, 0, 4).coerceIn(0, f.size / 16)
        val list = List(c) { Over(le(f, 4 + it * 16, 4)) }; overs = list; i = 4 + c * 16
        for (k in 0 until c) {
            i += 4
            for (j in 0 until le(f, 4 + k * 16 + 12, 1)) {
                if (i + 8 > f.size) return
                val start = le(f, i, 4); val fl = le(f, i + 4, 4); i += 8; val l = fl and 15
                if (fl and 0x20 != 0) i = lvl(f, i) { list[k].levels[l] = it; if (fl and 0x10 != 0) list[k].starts[l] = it.start } ?: return
                else if (fl and 0x10 != 0) list[k].starts[l] = start
            }
        }
    }

    /** Один уровень с места [at]; ответ - место за ним, null - данные кончились. */
    private fun lvl(b: ByteArray, at: Int, put: (ListLevel) -> Unit): Int? {
        if (at + 28 > b.size) return null
        var i = at + 28 + le(b, at + 24, 1) + le(b, at + 25, 1); val n = le(b, i, 2); i += 2
        if (i + n * 2 > b.size) return null
        val sb = StringBuilder(); for (k in 0 until n) { val c = le(b, i + k * 2, 2); if (c < 9) sb.append('%').append('1' + c) else sb.append(c.toChar()) }
        val fmt = when (le(b, at + 4, 1)) { 1 -> "upperRoman"; 2 -> "lowerRoman"; 3 -> "upperLetter"; 4 -> "lowerLetter"; 22 -> "decimalZero"; 23 -> "bullet"; 58 -> "russianLower"; 59 -> "russianUpper"; 255 -> "none"; else -> "decimal" }
        val fl = le(b, at + 5, 1)
        put(ListLevel(le(b, at, 4), fmt, sb.toString(), fl and 4 != 0, if (fl and 8 != 0) le(b, at + 26, 1) else null))
        return i + n * 2
    }

    private fun label(p: Pap): Pair<String, Boolean> {
        val k = p.ilfo ?: find(p.style) { it.pap.ilfo } ?: return "" to false
        val o = overs.getOrNull(k - 1) ?: return "" to false; val m = listLevels[o.lsid] ?: return "" to false
        val c = counters.getOrPut(o.lsid) { ListCounter() }
        val l = p.ilvl ?: find(p.style) { it.pap.ilvl } ?: 0
        o.starts.remove(l)?.let { c.restart(l, it) }   // свое начало действует при первом пункте этого уровня
        return c.next(l) { o.levels[it] ?: m[it] } to true
    }

    // ---------- сноски, надписи и фигуры ----------

    private class Range(val from: Int, val to: Int)
    /** Метка в тексте -> номер сноски и место ее текста. */
    private val noteAt = HashMap<Int, Pair<Boolean, Range>>()
    private class Shape(val pic: String?, val alt: String?, val hidden: Boolean, val hasPic: Boolean, val flags: Int)
    private val shapes = HashMap<Int, Shape>(); private val boxes = LinkedHashMap<Int, Range>(); private val anchors = HashMap<Int, Int>()
    /** Группа -> ее части. Якорь в тексте указывает только на группу. */
    private val kids = HashMap<Int, ArrayList<Int>>()
    /** Фигуры тела (не колонтитулов) по порядку; прочитанные или спрятанные вместе с текстом попадают в [met]. */
    private val body = ArrayList<Int>(); private val met = HashSet<Int>()

    private fun notes() {
        for ((ref, txt, end) in listOf(Triple(0xAA, 0xB2, false), Triple(0x20A, 0x212, true))) {
            val r = fc(ref); val t = fc(txt); val base = part(if (end) 5 else 1)
            for (i in 0 until minOf((r.size - 4) / 6, t.size / 4 - 1)) { budget.mem(60); noteAt[le(r, i * 4, 4)] = end to Range(base + le(t, i * 4, 4), base + le(t, i * 4 + 4, 4)) }
        }
    }

    private fun shapes() {
        val spa = fc(0x1DA); val n = (spa.size - 4) / 30
        for (i in 0 until n) { budget.mem(40); anchors[le(spa, i * 4, 4)] = le(spa, (n + 1) * 4 + i * 26, 4) }
        val tx = fc(0x25A); val m = (tx.size - 4) / 26; val base = part(6)
        for (i in 0 until m) { budget.mem(40); val o = (m + 1) * 4 + i * 22; val id = le(tx, o + 14, 4); if (id != 0 && le(tx, o + 8, 2) == 0) boxes.getOrPut(id) { Range(base + le(tx, i * 4, 4), base + le(tx, i * 4 + 4, 4)) } }
        if (anchors.isEmpty() && boxes.isEmpty()) return
        val art = fc(0x22A); val blips = ArrayList<String?>(); var main = false
        fun add(at: Int, len: Int): Int = shape(art, at, len)?.let { (id, s) ->
            budget.mem(60); shapes[id] = Shape(s.pic?.toIntOrNull()?.let { blips.getOrNull(it - 1) }, s.alt, s.hidden, s.hasPic, s.flags); if (main) body += id; id
        } ?: 0
        // Первая фигура группы - это сама группа, дальше идут части, среди них бывают другие группы. Весь рисунок тоже одна группа.
        fun group(from: Int, len: Int, depth: Int): Int {
            var own = 0
            records(art, from, from + len) { _, type, at, n ->
                val id = if (type == 0xF004) add(at, n) else if (type == 0xF003 && depth < 50) group(at, n, depth + 1) else 0
                if (id != 0) { if (own == 0) own = id else kids.getOrPut(own) { ArrayList() } += id }
                false
            }
            return own
        }
        records(art, 0, art.size) { ver, type, at, len ->
            when (type) {
                0xF007 -> {   // запись о картинке: сама она в потоке WordDocument
                    val off = le(art, at + 28, 4); val size = le(art, at + 20, 4)
                    budget.mem(30); blips += if (off >= 0 && size > 0) "doc/w$off" else null
                }
                0xF002 -> main = le(art, at - 9, 1) == 0   // байт перед рисунком: 0 тело, 1 колонтитулы
                0xF004 -> add(at, len)
                0xF003 -> group(at, len, 0)
            }
            ver == 15 && type != 0xF004 && type != 0xF003
        }
    }

    /** Обход записей рисунка Office. [f] отвечает, заходить ли внутрь. */
    private fun records(b: ByteArray, from: Int, to: Int, depth: Int = 0, f: (Int, Int, Int, Int) -> Boolean) {
        var i = from
        while (i + 8 <= to) {
            val v = le(b, i, 2); val type = le(b, i + 2, 2); val len = le(b, i + 4, 4)
            // Между рисунками тела и колонтитулов стоит лишний байт.
            if (type !in 0xF000..0xFFFF) { i++; continue }
            val end = if (len < 0 || len > to - i - 8) to else i + 8 + len
            if (f(v and 15, type, i + 8, end - i - 8) && depth < 50) records(b, i + 8, end, depth + 1, f)
            i = end
        }
    }

    /** Фигура: ее номер, номер картинки (в pic) и описание. */
    private fun shape(b: ByteArray, from: Int, len: Int): Pair<Int, Shape>? {
        var id = 0; var pib = 0; var alt: String? = null; var hidden = false; var flags = 0
        records(b, from, from + len) { v, type, at, n ->
            if (type == 0xF00A) { id = le(b, at, 4); flags = le(b, at + 4, 4) }
            if (type == 0xF00B || type == 0xF122) {
                val count = le(b, at - 8, 2) ushr 4; var extra = at + count * 6L   // длины из файла, сумма может не поместиться в Int
                for (k in 0 until count) {
                    val o = at + k * 6; if (o + 6 > at + n) break
                    val op = le(b, o, 2); val value = le(b, o + 2, 4)
                    if (op and 0x8000 != 0) {
                        if (op and 0x3FFF == 0x381 && value > 0 && extra + value <= at + n) alt = String(b, extra.toInt(), minOf(value, 16000), Charsets.UTF_16LE).trimEnd('\u0000').ifBlank { null }
                        extra += maxOf(0, value)
                    } else if (op and 0x3FFF == 0x104) pib = value
                    else if (op and 0x3FFF == 0x3BF) hidden = value and 0x20002 == 0x20002
                }
            }
            v == 15
        }
        return if (id == 0 && pib == 0 && alt == null) null else id to Shape("$pib", alt, hidden, pib > 0, flags)
    }

    // ---------- проход по тексту ----------

    private var level = 0; private var depth = 0

    /** Тело, сноска или надпись: знаки с [from] до [to]. */
    private fun walk(from: Int, to: Int) {
        if (++depth > 5) { depth--; return }
        var cp = from; var newPara = true; var float = -9; var inTable = false; var cell = false
        var pp = Pap(0); val fields = Fields(budget)
        val sb = StringBuilder(); var style = 0; var shown = true; var c = Chp()
        fun flush() { if (sb.isNotEmpty()) { if (shown && !fields.inCode) out.text(sb.toString(), style); sb.setLength(0) } }
        fun open() { if (!inTable) { out.tableStart(); inTable = true }; if (!cell) { out.cellStart(); cell = true } }
        fun endPara(p: Pap) { if (p.drop) out.joinPara() else { val (l, item) = label(p); out.endPara(level(p), l, item) }; fields.paraEnd(); newPara = true }
        var k = text.binarySearch { p -> if (p.end <= from) -1 else if (p.cp > from) 1 else 0 }.let { if (it < 0) -it - 1 else it }
        while (cp < to && k < text.size) {
            val p = text[k++]; if (p.cp >= to) break
            cp = maxOf(cp, p.cp); val end = minOf(to, p.end); val w = if (p.wide) 2 else 1; var runEnd = -1L
            while (cp < end) {
                val at = p.fc + (cp - p.cp).toLong() * w
                val n = minOf(end - cp, 16384); budget.work(n + 8); val b = word!!.bytes(at, n.toLong() * w)
                if (b.size < w) { cp = end; break }   // кусок за концом обрезанного файла
                for (i in 0 until b.size / w) {
                    val here = at + i * w
                    val ch = if (p.wide) le(b, i * 2, 2).toChar() else narrow(b[i].toInt() and 255)
                    if (newPara) { flush(); newPara = false; pp = papOf(k - 1, cp + i); level = level(pp); runEnd = -1
                        if (pp.table && !pp.rowEnd) open() else if (!pp.table && inTable) { if (cell) out.cellEnd(); cell = false; out.tableEnd(); inTable = false } }
                    if (here >= runEnd) {
                        flush(); c = chpAt(here); runEnd = chpx.end
                        shown = !c.deleted && !flag(c, pp.style) { it.hidden }
                        style = c.vert or if (level > 0) 0 else (if (flag(c, pp.style) { it.bold }) HtmlWriter.BOLD else 0) or (if (flag(c, pp.style) { it.italic }) HtmlWriter.ITALIC else 0)
                    }
                    val visible = shown && !fields.inCode
                    when {
                        ch == '\r' -> { flush(); if (!c.deleted) endPara(papAt(here)) }
                        // Конец раздела закрывает абзац, разрыв страницы стоит внутри него.
                        ch == '\u000C' -> { flush(); val q = papAt(here); if (papx.end == here + w) endPara(q) else sb.append(' ') }
                        ch == '\u0007' -> {
                            flush(); val q = papAt(here)
                            if (q.rowEnd) { if (cell) out.cellEnd(); cell = false; out.rowEnd() } else { open(); endPara(q); out.cellEnd(); cell = false }
                            newPara = true
                        }
                        ch == '\u000B' -> { flush(); if (visible) out.br() }
                        ch == '\u0013' -> { flush(); fields.begin() }
                        ch == '\u0014' -> { flush(); fields.separate() }
                        ch == '\u0015' -> { flush(); fields.end() }
                        ch == '\u001E' -> sb.append('-')
                        ch == '\u000E' -> sb.append(' ')   // разрыв колонки внутри абзаца
                        ch == '\u0001' -> { flush(); if (visible && !c.data && !c.ole && c.pic >= 0 && float != cp + i - 1) inline(c.pic) }   // после 08 стоит запасная копия той же фигуры
                        ch == '\u0008' -> { flush(); anchors[cp + i]?.let { if (floating(it, visible)) float = cp + i } }
                        c.special && (ch == '(' || ch == '\u0002' || ch == '\u0005') || ch == '\u0002' -> { flush(); if (visible) noteAt[cp + i]?.let { (e, r) -> note(cp + i, e, r) } }
                        else -> { if (noteAt.isNotEmpty() && depth == 1 && cp + i in noteAt) { flush(); if (visible) { val (e, r) = noteAt.getValue(cp + i); note(cp + i, e, r, ch.toString()) } } else sb.append(ch) }
                    }
                }
                cp += b.size / w; flush()
            }
        }
        flush()
        if (cell) { out.endPara(); out.cellEnd() }
        if (inTable) out.tableEnd() else if (!newPara) endPara(pp)
        depth--
    }

    private val ansi = String(ByteArray(256) { it.toByte() }, charset("windows-1252"))
    /** Однобайтный кусок всегда в cp1252: русские буквы Word хранит в кусках UTF-16. */
    private fun narrow(b: Int) = ansi[b]

    private fun note(cp: Int, end: Boolean, r: Range, label: String? = null) {
        if (depth > 1) return
        val key = "n$cp"; val lv = level
        out.noteRef(key, end, label); out.noteStart(key); walk(r.from, r.to); out.noteEnd(); level = lv
    }

    /** Фигура или группа со всеми частями. show = false - якорь скрыт, фигура только отмечается. false - нет ни картинки, ни текста.
     *  Слишком глубокая часть остается неотмеченной, ее дочитает [leftovers]. */
    private fun floating(id: Int, show: Boolean = true, deep: Int = 0): Boolean {
        if (deep > 50 || !met.add(id)) return false
        val s = shapes[id]; val see = show && s?.hidden != true; var any = false
        if (s != null && s.hasPic) { any = true; if (see) { out.img(s.pic ?: "", withGroup(s.alt)); groupAlt = null } }
        boxes[id]?.let { any = true; if (see) { val lv = level; out.boxStart(); walk(it.from, it.to); out.boxEnd(); level = lv } }
        kids[id]?.let { parts ->
            // Описание группы звучит один раз: у ее первой картинки, перед собственным описанием той.
            val was = groupAlt; groupAlt = withGroup(s?.alt)
            for (k in parts) if (floating(k, see, deep + 1)) any = true
            if (groupAlt != null) groupAlt = was
        }
        return any
    }
    private var groupAlt: String? = null
    private fun withGroup(own: String?): String? = listOf(groupAlt, own).mapNotNull { HtmlWriter.altText(it)?.ifEmpty { null } }.distinct()
        .reduceOrNull { a, b -> if (a.last() in ".!?") "$a $b" else "$a. $b" }

    /** Фигуры, на которые текст так и не указал (сломан якорь или связь с группой): лучше прочитать их в конце, чем потерять. */
    private fun leftovers() {
        // 4 корень рисунка, 8 удаленная фигура, 0x400 фон страницы
        for (id in body + boxes.keys) if (id !in met && (shapes[id]?.flags ?: 0) and 0x40C == 0) { floating(id); out.endPara() }
    }

    // ---------- картинки ----------

    /** Картинка в строке: в потоке Data заголовок, фигура со свойствами и сам файл картинки. */
    private fun inline(at: Int) {
        val d = data ?: return; val h = d.bytes(at.toLong(), 68); if (h.size < 68) return
        val size = le(h, 0, 4); val head = le(h, 4, 2); val mm = le(h, 6, 2); if (size <= head) return
        // Описание всегда в начале, до пикселей.
        val b = d.bytes(at.toLong() + head, minOf(size - head, 1 shl 16).toLong()); budget.work(b.size / 16); var s: Shape? = null
        val from = if (mm == 0x66) 1 + le(b, 0, 1) else 0
        records(b, from, b.size) { _, type, p, n -> if (type == 0xF004 && s == null) s = shape(b, p, n)?.second; false }
        if (s?.hidden != true) out.img("doc/d$at", s?.alt)
    }

    override fun image(key: String, limit: Int): ByteArray? {
        val at = key.drop(5).toIntOrNull() ?: return null
        if (key.startsWith("doc/w")) { val w = word ?: cfb?.stream("WordDocument") ?: return null; return blip(w, at.toLong(), Long.MAX_VALUE, limit) }
        if (!key.startsWith("doc/d")) return null
        val d = data ?: return null; val h = d.bytes(at.toLong(), 68); val size = le(h, 0, 4); var i = at.toLong() + le(h, 4, 2); val end = at.toLong() + size
        if (h.size < 68) return null
        if (le(h, 6, 2) == 0x66) i += 1 + le(d.bytes(i, 1), 0, 1)
        while (i + 8 <= end) {
            val r = d.bytes(i, 8); if (r.size < 8) return null
            val type = le(r, 2, 2); val n = le(r, 4, 4); if (n < 0) return null
            if (type == 0xF007) { val name = le(d.bytes(i + 8 + 33, 1), 0, 1); return blip(d, i + 8 + 36 + name, end, limit) }
            if (type in 0xF018..0xF117) return blip(d, i, end, limit)
            i += 8L + n
        }
        return null
    }

    /** Запись с картинкой: 8 байт заголовка, один или два отпечатка по 16 байт, байт метки, файл. */
    private fun blip(s: Cfb.Stream, at: Long, end: Long, limit: Int): ByteArray? {
        val r = s.bytes(at, 8 + 40); if (r.size < 8) return null
        val type = le(r, 2, 2); val n = le(r, 4, 4); if (n !in 17..OfficeZip.MAX_IMAGE || at + 8 + n > end) return null
        val two = le(r, 0, 2) ushr 4 and 1 == 1 && type != 0xF01E || type == 0xF01E && le(r, 0, 2) ushr 4 == 0x6E1
        val skip = if (two) 33 else 17
        val b = s.bytes(at + 8 + skip, minOf(n - skip, limit).toLong())
        return if (type == 0xF01F) dibToBmp(b) else if (isImage(b, 0)) b else null
    }

    // ---------- имя и автор ----------

    private fun summary(): Pair<String, String> {
        val b = cfb?.stream("\u0005SummaryInformation")?.let { it.bytes(0, 1L shl 20) } ?: return "" to ""
        val sec = le(b, 44, 4); if (sec !in 0..b.size) return "" to ""
        val at = HashMap<Int, Int>(); for (i in 0 until le(b, sec + 4, 4).coerceIn(0, 100)) at[le(b, sec + 8 + i * 8, 4)] = sec + le(b, sec + 12 + i * 8, 4)
        val cp = at[1]?.let { le(b, it + 4, 2) } ?: 1252
        val cs = when (cp) { 65001 -> Charsets.UTF_8; 1200 -> Charsets.UTF_16LE; 10000 -> Charsets.ISO_8859_1; else -> runCatching { charset("windows-$cp") }.getOrDefault(Charsets.UTF_8) }
        fun str(id: Int): String {
            val o = at[id] ?: return ""; val n = le(b, o + 4, 4); val wide = le(b, o, 4) == 31
            if (n <= 0 || o < 0 || o + 8L + n * (if (wide) 2L else 1L) > b.size) return ""
            return String(b, o + 8, if (wide) n * 2 else n, if (wide) Charsets.UTF_16LE else cs).substringBefore('\u0000')
        }
        return str(2) to str(4)
    }
}
