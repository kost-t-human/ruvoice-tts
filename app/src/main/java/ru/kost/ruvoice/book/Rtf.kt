package ru.kost.ruvoice.book

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * RTF. Разбор идет по байтам с диска одним проходом, в памяти только собранный html. Читается текст в кодировке шрифта, заголовки по
 * стилям и уровню структуры, номера списков (их пишет сам редактор), таблицы, надписи, сноски и картинки. Не читаются удаленное,
 * коды полей, примечания, колонтитулы, скрытый текст.
 * ponytail: старые рисованные объекты (\do) и русские буквы шрифтов Symbol и Wingdings пропадают; добавить, если пожалуются.
 */
internal class Rtf(private val file: File) : HtmlConverter {
    private enum class Dest { TEXT, SKIP, PICT, SHAPE, FONTS, STYLES, INFO, TITLE, AUTHOR, LABEL, NAME, VALUE }
    private class St {
        var dest = Dest.TEXT; var start = 0L; var uc = 1; var font = -1; var end: (() -> Unit)? = null
        var bold = false; var italic = false; var hidden = false; var deleted = false; var vert = 0
        var table = false; var style = 0; var outline: Int? = null; var drop = false; var list = false
        fun copy(at: Long) = St().also {
            it.dest = dest; it.start = at; it.uc = uc; it.font = font; it.table = table; it.style = style; it.outline = outline; it.drop = drop; it.list = list
            it.bold = bold; it.italic = italic; it.hidden = hidden; it.deleted = deleted; it.vert = vert
        }
        fun plain() { bold = false; italic = false; hidden = false; deleted = false; vert = 0; font = -1 }
        fun pard() { table = false; style = 0; outline = null; drop = false; list = false }
    }
    /** Место в тексте: свое у документа, каждой сноски и каждой надписи. */
    private class Place { var table = false; var cell = false; var row = false; var label = ""; var item = false }
    private class Shape { var alt: String? = null; var pic: String? = null; var hidden = false }

    private val budget = Budget(); private val out = HtmlWriter(budget)
    private var st = St(); private val stack = ArrayList<St>(); private var over = 0
    private var at = Place(); private val places = ArrayList<Place>(); private val shapes = ArrayList<Shape>()
    private val fonts = HashMap<Int, Int>(); private var fontDef = 0; private var deff = 0; private var ansi: Int? = null; private var lang = 0
    private val heads = HashMap<Int, Int>()
    private var fresh = -1L   // место, до которого в группе еще ничего не было, кроме переводов строк
    private val bytes = ByteArrayOutputStream(); private val cap = StringBuilder(); private var skip = 0; private var propName = ""
    private var title = ""; private var author = ""

    override fun close() {}

    override fun convert(): HtmlBook {
        var damaged = false
        Src(file).use { s ->
            var b = s.read(); while (b == 0xEF || b == 0xBB || b == 0xBF || b in 9..32) b = s.read()
            val from = s.pos - 1
            if (b != '{'.code || !s.match("\\rt")) throw BookError(BookError.Reason.DAMAGED, "rtf")
            s.seek(from)
            try { run(s); flush() } catch (e: OfficeLimit) { damaged = true }
            if (stack.isNotEmpty()) damaged = true
        }
        return out.finish(title, author, "", damaged)
    }

    private fun run(s: Src) {
        while (true) {
            val b = s.read()
            when (b) {
                -1 -> return
                '{'.code -> { flush(); skip = 0; fresh = s.pos; if (stack.size < 1000) { stack += st; st = st.copy(s.pos - 1); if (st.dest == Dest.STYLES) cap.setLength(0) } else over++ }
                '}'.code -> { flush(); skip = 0; if (over > 0) over-- else groupEnd()
                    if (stack.isEmpty() && !s.ahead("\\par")) return }
                '\\'.code -> control(s)
                13, 10, 0 -> if (fresh == s.pos - 1) fresh++
                9 -> { flush(); put(" ") }
                else -> char(b)
            }
        }
    }

    private fun groupEnd() {
        val e = st; e.end?.invoke()
        if (e.dest == Dest.STYLES && cap.isNotBlank()) {
            val n = cap.toString().substringBefore(';').trim().lowercase()
            val l = e.outline?.let { if (it in 0..8) it + 1 else 0 } ?: headRe.matchEntire(n)?.let { it.groupValues[1].toInt() } ?: if (n == "title" || n == "название") 1 else 0
            budget.mem(40); heads.getOrPut(e.style) { l }; cap.setLength(0)
        }
        // Лишняя скобка в середине файла не повод бросать остаток книги (в run: если дальше есть абзацы, чтение идет дальше).
        if (stack.isNotEmpty()) st = stack.removeAt(stack.size - 1) else { e.end = null; e.dest = Dest.TEXT }
    }

    private fun control(s: Src) {
        val c = s.read()
        if (c < 0) return
        if (!isLetter(c)) {
            if (c == '\''.code) {
                val h = Character.digit(s.read(), 16); val l = Character.digit(s.read(), 16)
                if (h >= 0 && l >= 0) char(h * 16 + l)
                return
            }
            if (c == '*'.code) { star(s); return }
            if (c == '\\'.code || c == '{'.code || c == '}'.code) { char(c); return }
            flush()
            if (c == 13 || c == 10) { par(); return }
            if (skip > 0) { skip--; return }
            if (c == '~'.code) put(" ") else if (c == '_'.code) put("-")   // \- мягкий перенос, остальное служебное
            return
        }
        flush()
        val w = s.word(c)
        if (w == "u") { if (s.num != null) unicode(s.num!!); return }
        // Заменой после \u бывает и слово, например \u8212\emdash. Остальные слова - уже настоящие команды: замену писали не все.
        if (skip > 0 && w in signs) { skip--; return }
        skip = 0
        if (w == "bin") { s.seek(minOf(s.pos + maxOf(0, s.num ?: 0), s.size)); return }
        if (st.dest != Dest.SKIP) word(w, s.num, s)
    }

    /** {\*\слово: незнакомое слово значит пропустить группу целиком. */
    private fun star(s: Src) {
        flush(); val first = fresh == s.pos - 2   // не в начале группы звездочка ничего не значит
        var c = s.read(); while (c == 13 || c == 10 || c == 32) c = s.read()
        if (c != '\\'.code) { if (c >= 0) s.seek(s.pos - 1); return }
        val w = s.word(s.read()); val n = s.num
        if (w == "bin") { s.seek(minOf(s.pos + maxOf(0, n ?: 0), s.size)); return }
        if (st.dest == Dest.SKIP) return
        // \upr{\title ???}{\*\ud{\title настоящее имя}}: второй вариант перекрывает первый
        if (!first || w == "ud" && st.dest == Dest.INFO || w == "shppict" || w == "footnote" || w == "picprop" || w == "shpinst") word(w, n, s) else st.dest = Dest.SKIP
    }

    private fun word(w: String, n: Int?, s: Src) {
        val on = n != 0; val st = st
        if (st.dest == Dest.PICT && w != "picprop" && w != "sp" && w != "sn" && w != "sv") return
        when (w) {
            "par", "sect" -> par()
            "line" -> if (live()) { place(); out.br() }
            "tab", "page", "column", "emspace", "enspace", "qmspace" -> put(" ")
            "cell" -> cell()
            "row" -> { if (at.cell) { out.endPara(); out.cellEnd(); at.cell = false }; out.rowEnd(); at.row = false }
            "nestcell" -> par()
            "trowd" -> at.row = true
            "intbl" -> st.table = on
            "pard" -> st.pard()
            "plain" -> st.plain()
            "b" -> st.bold = on
            "i" -> st.italic = on
            "v" -> st.hidden = on
            "deleted", "mvf" -> st.deleted = on
            "super" -> st.vert = if (on) HtmlWriter.SUP else 0
            "sub" -> st.vert = if (on) HtmlWriter.SUB else 0
            "nosupersub" -> st.vert = 0
            "s" -> st.style = n ?: 0
            "outlinelevel" -> st.outline = n
            "dropcapli" -> st.drop = (n ?: 0) > 0
            "ls" -> st.list = (n ?: 0) > 0
            "f" -> if (st.dest == Dest.FONTS) fontDef = n ?: 0 else st.font = n ?: 0
            "fcharset" -> if (st.dest == Dest.FONTS) { budget.mem(40); fonts[fontDef] = n ?: 0 }
            "deff" -> deff = n ?: 0
            "deflang" -> lang = n ?: 0
            "ansicpg" -> ansi = n
            "mac" -> ansi = ansi ?: 10000
            "pc" -> ansi = ansi ?: 437
            "pca" -> ansi = ansi ?: 850
            "uc" -> st.uc = (n ?: 1).coerceIn(0, 32)
            "emdash" -> put("—")
            "endash" -> put("–")
            "lquote" -> put("‘")
            "rquote" -> put("’")
            "ldblquote" -> put("“")
            "rdblquote" -> put("”")
            "bullet" -> put("•")
            "fonttbl" -> st.dest = Dest.FONTS
            "stylesheet" -> st.dest = Dest.STYLES
            "info" -> st.dest = Dest.INFO
            "title", "author" -> if (st.dest == Dest.INFO) {
                st.dest = if (w == "title") Dest.TITLE else Dest.AUTHOR; cap.setLength(0)
                st.end = { if (w == "title") title = "$cap" else author = "$cap"; cap.setLength(0) }
            }
            "listtext", "pntext" -> if (st.dest == Dest.TEXT) {
                // Маркер второго уровня в Word - буква "o" шрифтом Courier New. Номер "o" без скобки или точки почти не встречается.
                st.dest = Dest.LABEL; cap.setLength(0)
                st.end = { at.item = true; at.label = cap.toString().takeIf { it.any(Char::isLetterOrDigit) && it.trim() != "o" } ?: ""; cap.setLength(0) }
            }
            "footnote" -> if (st.dest == Dest.TEXT) { if (live()) note(s.match("\\ftnalt")) else st.dest = Dest.SKIP }
            "pict" -> pict()
            "shp", "shpgrp" -> st.dest = Dest.SHAPE
            "shpinst" -> {
                st.dest = Dest.SHAPE; val sh = Shape(); shapes += sh; val show = live()
                st.end = { shapes.remove(sh); if (sh.pic != null && !sh.hidden && show) { place(); out.img(sh.pic!!, sh.alt) } }
            }
            "shptxt" -> if (st.dest == Dest.SHAPE) if (!live() || shapes.lastOrNull()?.hidden == true) st.dest = Dest.SKIP else {
                st.dest = Dest.TEXT; st.plain(); st.pard(); places += at; at = Place(); out.boxStart()
                st.end = { out.boxEnd(); at = places.removeAt(places.size - 1) }
            }
            "sn" -> { st.dest = Dest.NAME; cap.setLength(0); st.end = { propName = cap.toString().trim(); cap.setLength(0) } }
            "sv" -> { val name = propName; st.dest = Dest.VALUE; cap.setLength(0); st.end = { prop(name, cap.toString().trim()); cap.setLength(0) } }
            "result" -> st.dest = Dest.TEXT
            in skipped -> st.dest = Dest.SKIP
        }
    }

    private fun prop(name: String, value: String) {
        val sh = shapes.lastOrNull() ?: return
        when (name) { "wzDescription" -> sh.alt = value.ifEmpty { null }; "fHidden" -> sh.hidden = value == "1" }
    }

    private fun note(end: Boolean) {
        val key = "n${st.start}"
        place(); out.noteRef(key, end); out.noteStart(key)
        st.plain(); st.pard(); places += at; at = Place()
        st.end = { out.noteEnd(); at = places.removeAt(places.size - 1) }
    }

    /** Картинка запоминается местом группы в файле. Внутри фигуры (pib) она ждет описания, которое стоит дальше. */
    private fun pict() {
        val inShape = st.dest == Dest.VALUE; if (!inShape && st.dest != Dest.TEXT) { st.dest = Dest.SKIP; return }
        val key = "pict/${st.start}"; val sh = Shape(); val owner = shapes.lastOrNull(); val pib = propName == "pib"; val show = live()
        shapes += sh; st.dest = Dest.PICT
        st.end = { shapes.remove(sh); if (inShape) { if (pib) owner?.pic = key } else if (show) { place(); out.img(key, sh.alt) } }
    }

    // ---------- абзацы и таблицы ----------

    private fun live() = st.dest == Dest.TEXT && !st.hidden && !st.deleted || st.dest == Dest.SHAPE && !st.hidden && !st.deleted

    /** Перед любым содержимым: открывает ячейку или закрывает кончившуюся таблицу. */
    private fun place() {
        if (st.table || at.row) openCell() else if (at.table && !at.cell) { out.tableEnd(); at.table = false }
    }
    private fun openCell() {
        if (!at.table) { out.tableStart(); at.table = true }
        if (!at.cell) { out.cellStart(); at.cell = true }
    }
    private fun cell() { if (st.dest != Dest.TEXT) return; openCell(); endPara(); out.cellEnd(); at.cell = false }
    private fun par() {
        if (st.dest != Dest.TEXT) return
        if (st.hidden || st.deleted) return   // знак абзаца удален вместе с текстом
        place(); endPara()
    }
    private fun endPara() {
        if (st.drop) { out.joinPara(); return }
        val o = st.outline; val level = if (o != null) { if (o in 0..8) o + 1 else 0 } else heads[st.style] ?: 0
        out.endPara(level, at.label, at.item || st.list); at.label = ""; at.item = false
    }

    // ---------- текст ----------

    private fun char(b: Int) { if (skip > 0) skip-- else if (st.dest != Dest.SKIP && st.dest != Dest.PICT) { bytes.write(b); if (bytes.size() > 8192 && (b < 128 || bytes.size() > 1 shl 16)) flush() } }

    private fun unicode(n: Int) {
        val c = (n and 0xFFFF).toChar()
        if (st.dest != Dest.SKIP && c !in '\uF000'..'\uF0FF' && !(st.dest == Dest.LABEL && set() == 2)) put(c.toString())
        skip = st.uc
    }
    /** Набор знаков текущего шрифта (\fcharset). */
    private fun set() = fonts[if (st.font >= 0) st.font else deff] ?: 0

    private fun flush() {
        if (bytes.size() == 0) return
        val b = bytes.toByteArray(); bytes.reset()
        // Символьный шрифт: старшая половина это значки, буквами их читать нельзя. В маркере списка значок любая буква: "v", "q", "n".
        if (set() == 2 && st.dest == Dest.LABEL) return
        put(if (set() == 2) String(b, Charsets.ISO_8859_1).filter { it < '\u0080' } else String(b, charset(set())))
    }

    private fun put(s: String) {
        when (st.dest) {
            Dest.TEXT -> if (live()) { if (s.isNotBlank()) place(); out.text(s, (if (st.bold && !head()) HtmlWriter.BOLD else 0) or (if (st.italic && !head()) HtmlWriter.ITALIC else 0) or st.vert) }
            Dest.STYLES, Dest.TITLE, Dest.AUTHOR, Dest.LABEL, Dest.NAME, Dest.VALUE -> if (cap.length < 10_000) cap.append(s)
            else -> {}
        }
    }
    private fun head() = st.outline?.let { it in 0..8 } ?: ((heads[st.style] ?: 0) > 0)

    private val sets = HashMap<Int, Charset>()
    /** Кодировка по \fcharset. Для латинского набора берется кодировка документа: старые русские файлы ставят 0 у русских шрифтов.
     *  Она бывает указана и после таблицы шрифтов, поэтому запоминается кодировка по номеру страницы, а не по набору. */
    private fun charset(set: Int): Charset {
        val doc = ansi ?: if (lang == 1049) 1251 else 1252
        val cp = when (set) {
            77 -> 10000; 128 -> 932; 129 -> 949; 134 -> 936; 136 -> 950; 161 -> 1253; 162 -> 1254; 163 -> 1258; 177 -> 1255; 178 -> 1256; 186 -> 1257; 204 -> 1251; 222 -> 874; 238 -> 1250
            else -> doc
        }
        return sets[cp] ?: page(cp).also { budget.mem(100); sets[cp] = it }
    }
    private fun page(cp: Int): Charset {
        val names = when (cp) {
            65001 -> listOf("UTF-8"); 10000 -> listOf("x-MacRoman", "macintosh"); 10007 -> listOf("x-MacCyrillic", "x-mac-cyrillic"); 932 -> listOf("windows-31j", "Shift_JIS"); 936 -> listOf("GBK"); 949 -> listOf("x-windows-949", "windows-949", "EUC-KR")
            950 -> listOf("Big5"); 874 -> listOf("x-windows-874", "TIS-620"); 20866 -> listOf("KOI8-R"); in 400..899 -> listOf("IBM$cp", "cp$cp"); else -> listOf("windows-$cp", "cp$cp")
        }
        return names.firstNotNullOfOrNull { n -> runCatching { Charset.forName(n) }.getOrNull() } ?: Charset.forName("windows-1252")
    }

    // ---------- картинки ----------

    override fun image(key: String, limit: Int): ByteArray? = try { key.removePrefix("pict/").toLongOrNull()?.let { picture(it, limit) } } catch (e: OfficeLimit) { null }

    private fun picture(pos: Long, limit: Int): ByteArray? {
        return Src(file).use { s ->
            if (pos !in 0 until s.size) return null
            s.seek(pos); if (s.read() != '{'.code) return null
            val o = ImageBytes(); var depth = 1; var hi = -1; var dib = false
            while (depth > 0 && o.size() < limit) {
                val c = s.read()
                when {
                    c < 0 -> break
                    c == '{'.code -> depth++
                    c == '}'.code -> depth--
                    c == '\\'.code -> {
                        val d = s.read()
                        if (isLetter(d)) {
                            val w = s.word(d); if (w == "dibitmap") dib = true
                            if (w == "bin") { val n = minOf((s.num ?: 0).toLong(), s.size - s.pos).coerceAtLeast(0); if (depth == 1) { for (i in 0 until minOf(n, (limit - o.size()).toLong())) o.write(s.read()) } else s.seek(s.pos + n) }
                        }
                    }
                    depth == 1 -> { val d = Character.digit(c, 16); if (d >= 0) { if (hi < 0) hi = d else { o.write(hi * 16 + d); hi = -1 } } }
                }
            }
            val b = o.toByteArray()
            if (isImage(b, 0)) b else if (dib) dibToBmp(b) else null
        }
    }

    /** Файл с буфером и местом в нем. */
    private class Src(file: File) : Closeable {
        private val f = RandomAccessFile(file, "r"); val size = f.length(); private val buf = ByteArray(1 shl 16); private var base = 0L; private var n = 0; private var i = 0
        var num: Int? = null
        val pos get() = base + i
        fun read(): Int { if (i >= n) { checkStop(); base += n; i = 0; n = maxOf(0, f.read(buf)); if (n == 0) return -1 }; return buf[i++].toInt() and 255 }
        fun seek(p: Long) { if (p >= base && p <= base + n) i = (p - base).toInt() else { f.seek(p); base = p; n = 0; i = 0 } }
        /** Стоит ли дальше [w] (через пробелы и переводы строк); если нет, место не меняется. */
        fun match(w: String): Boolean {
            val from = pos; var c = read(); while (c == 32 || c == 13 || c == 10) c = read()
            for (k in w.indices) { if (c != w[k].code) { seek(from); return false }; if (k < w.length - 1) c = read() }
            return true
        }
        private var found = -1L
        /** Есть ли [w] в следующем мегабайте; место не меняется. Найденное место помнится: лишние скобки идут подряд тысячами. */
        fun ahead(w: String): Boolean {
            if (pos <= found) return true
            val from = pos; var k = 0; var c = read(); var left = 1 shl 20
            while (c >= 0 && left-- > 0) { k = if (c == w[k].code) k + 1 else if (c == w[0].code) 1 else 0; if (k == w.length) break; c = read() }
            if (k == w.length) found = pos - w.length
            seek(from); return k == w.length
        }
        /** Управляющее слово с первой буквой [first]; число после него в [num], пробел-разделитель съеден. */
        fun word(first: Int): String {
            num = null; val sb = StringBuilder(); var c = first
            while (isLetter(c) && sb.length < 40) { sb.append(c.toChar()); c = read() }
            val neg = c == '-'.code; if (neg) c = read()
            if (c in 48..57) { var v = 0L; while (c in 48..57) { if (v < 100_000_000_000L) v = v * 10 + (c - 48); c = read() }; num = (if (neg) -v else v).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt() }
            if (c != 32 && c >= 0) seek(pos - 1)
            return sb.toString()
        }
        override fun close() = f.close()
    }

    private companion object {
        fun isLetter(c: Int) = c in 97..122 || c in 65..90
        /** Слова, которые сами по себе знак текста. */
        val signs = setOf("emdash", "endash", "lquote", "rquote", "ldblquote", "rdblquote", "bullet", "emspace", "enspace", "qmspace")
        val headRe = Regex("(?:heading|заголовок) ?([1-9])")
        val skipped = setOf("colortbl", "filetbl", "listtable", "listoverridetable", "revtbl", "header", "headerl", "headerr", "headerf", "footer", "footerl", "footerr", "footerf",
            "ftnsep", "ftnsepc", "ftncn", "aftnsep", "aftnsepc", "aftncn", "fldinst", "nonshppict", "shprslt", "xe", "tc", "tcn", "annotation", "atnid", "atnauthor", "template", "comment",
            "objdata", "objclass", "objname", "objalias", "datafield", "private", "pntxta", "pntxtb", "bkmkstart", "bkmkend", "nonesttables", "rxe", "txe", "do", "keywords", "subject", "doccomm", "operator")
    }
}
