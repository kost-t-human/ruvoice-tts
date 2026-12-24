package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book

// Общее для mobi, pdb и fb3: проход по чужой разметке в байтах (места ссылок в mobi это смещения в байтах) и сборка простого html.

/** Тег исходника: имя строчными буквами вместе с префиксом, атрибуты без префикса. */
internal class Tag(private val src: String) {
    val close = src.startsWith("</")
    val empty = src.endsWith("/>")
    val name: String = (if (close) 2 else 1).let { a -> var b = a; while (b < src.length && (src[b].isLetterOrDigit() || src[b] in ":_-.")) b++; src.substring(a, b).lowercase() }
    // Без Regex: на Android он на порядок медленнее, а тегов в книге десятки тысяч.
    private val attrs: Map<String, String> by lazy(LazyThreadSafetyMode.NONE) {
        if ('=' !in src && "hidden" !in src.lowercase()) return@lazy emptyMap()
        val m = HashMap<String, String>(); val n = src.length - 1; var i = name.length + 1   // n - место закрывающего >
        while (i < n) {
            if (!src[i].isLetterOrDigit() && src[i] != '_') { i++; continue }
            val a = i; while (i < n && (src[i].isLetterOrDigit() || src[i] in ":_.-")) i++
            val k = src.substring(a, i).lowercase()
            while (i < n && src[i].isWhitespace()) i++
            if (i >= n || src[i] != '=') { if (k == "hidden" && k !in m) m[k] = ""; continue }
            i++; while (i < n && src[i].isWhitespace()) i++
            val v: String; val end = if (i < n && src[i] in "\"'") src.indexOf(src[i], i + 1) else -1
            if (end > 0) { v = src.substring(i + 1, end); i = end + 1 }
            else { val from = i; while (i < n && !src[i].isWhitespace()) i++; v = src.substring(from, i).removeSuffix("/").trim('"', '\'') }
            if (k !in m) m[k] = v
            k.substringAfter(':').let { if (it !in m) m[it] = v }
        }
        m
    }
    operator fun get(attr: String): String? = attrs[attr]
}

/** Тексты и теги по порядку. Сущности DTD не раскрываются никогда, оборванный тег в конце файла выбрасывается. */
internal class MarkupScan(val b: ByteArray, val n: Int, val dec: (Int, Int) -> String) {
    private val missing = HashSet<String>()   // чего до конца файла точно нет: второй раз не ищем, иначе проход станет квадратичным

    /** [text] получает границы в байтах и признак CDATA; [tag] возвращает, с какого байта идти дальше. */
    fun run(text: (Int, Int, Boolean) -> Unit, tag: (Int, Int, Tag) -> Int) = run(0, text, tag)
    fun run(from: Int, text: (Int, Int, Boolean) -> Unit, tag: (Int, Int, Tag) -> Int) {
        var i = from; var k = 0
        while (i < n) {
            if (++k and 1023 == 0) checkStop()
            if (b[i] != LT || !opens(i)) {
                var j = i + 1; while (j < n && !(b[j] == LT && opens(j)) && !(j - i > CHUNK && b[j - 1] in 0..0x3F)) j++   // мегабайты текста без тегов идут частями
                text(i, j, false); i = j; continue
            }
            if (at(i, "<!--")) { val e = find("-->", i + 4); i = if (e < 0) i + 4 else e + 3; continue }
            if (at(i, "<![CDATA[")) { val e = find("]]>", i + 9).let { if (it < 0) n else it }; if (e > i + 9) text(i + 9, e, true); i = e + 3; continue }
            var e = tagEnd(i); if (e < 0) return
            // Внутри DOCTYPE бывают свои объявления в скобках: ни раскрывать, ни читать вслух их не надо.
            if (at(i, "<!doctype")) find("[", i, e).let { if (it > 0) find("]", it) else -1 }.let { if (it >= e) e = find(">", it).let { g -> if (g < 0) n else g + 1 } }
            i = if (b[i + 1] == '!'.code.toByte() || b[i + 1] == '?'.code.toByte()) e else maxOf(e, tag(i, e, Tag(dec(i, e))))
        }
    }

    private fun opens(i: Int): Boolean = i + 1 < n && b[i + 1].toInt().toChar().let { it in 'a'..'z' || it in 'A'..'Z' || it == '!' || it == '?' || it == '/' }
    private fun at(i: Int, s: String): Boolean { if (i + s.length > n) return false; for (k in s.indices) if (low(b[i + k].toInt()) != low(s[k].code)) return false; return true }
    private fun low(c: Int) = if (c in 65..90) c or 32 else c

    /** Место строки (латиница без учета регистра) или -1. */
    fun find(s: String, from: Int, to: Int = n): Int {
        if (s in missing) return -1
        for (i in from..to - s.length) if (at(i, s)) return i
        if (to == n) missing += s
        return -1
    }

    fun has(s: String, from: Int, to: Int): Boolean { for (i in from..to - s.length) if (at(i, s)) return true; return false }

    /** Байт после закрывающего тега [name]; -1, если его нет. [within] - насколько далеко он может стоять: без предела искать можно, только
     *  если найденное будет пропущено, иначе каждый такой тег обходил бы остаток книги заново. */
    fun after(name: String, from: Int, within: Int = Int.MAX_VALUE): Int { val a = find("</$name", from, minOf(n.toLong(), from.toLong() + within).toInt()); if (a < 0) return -1; val e = find(">", a); return if (e < 0) n else e + 1 }

    /** Знак > внутри кавычек тег не закрывает; если кавычки непарные, тег кончается на первом >. */
    private fun tagEnd(i: Int): Int {
        var q = 0; var first = -1; var j = i + 1
        while (j < n) {
            val c = b[j].toInt()
            if (c == '>'.code) { if (q == 0) return j + 1; if (first < 0) first = j + 1 }
            else if (q != 0 && (c == '<'.code || j - i > MAX_TAG) && first >= 0) return first
            else if (c == '"'.code || c == '\''.code) { if (q == 0) q = c else if (q == c) q = 0 }
            j++
        }
        return first
    }
    private companion object { const val LT = '<'.code.toByte(); const val MAX_TAG = 32 * 1024; const val CHUNK = 1 shl 16 }
}

/** Пункт оглавления: id места в html. */
internal class TocEntry(val title: String, val id: String, val level: Int)

/** Дальше не помещается в память телефона: отдается то, что собрано. */
internal class HtmlLimit : RuntimeException("предел размера книги")

/**
 * Собирает html из разметки любого качества: абзацы и строчные теги всегда закрыты, текст вне абзаца получает свой `<p>`.
 * Место ссылки ([mark]) становится id ближайшего следующего блока или пустой `<a id>` внутри абзаца. [titles] - название главы
 * по id: абзац с таким же текстом на этом месте становится заголовком.
 */
internal class HtmlOut(size: Int, private val titles: Map<String, TocEntry> = emptyMap(), private val limit: Int = MAX) {
    private class Inline(val name: String, val open: String, val outside: Boolean)
    private class Box(val tag: String, val shown: Boolean, val note: Boolean)
    private val sb = StringBuilder(minOf(size, limit) / 2 + 64).append("<html><body>\n")
    private var leaf: String? = null; private var leafAt = 0; private var full = true   // открытый абзац или заголовок, его место в sb, есть ли в нем что показать
    private val boxes = ArrayList<Box>()
    private val want = ArrayList<Inline>(); private val have = ArrayList<Inline>()
    private val marks = ArrayDeque<String>()   // kotlin.collections: из начала берется без сдвига остальных
    private var breaks = 0                                         // <br> подряд, еще не выписанные
    private var expect = ""; private var level = 0
    private val unnamed = ArrayList<String>()
    /** Первые слова после места из [nameless]: название главы без оглавления. */
    val firstText = HashMap<String, String>()
    /** Все места, которые попали в html. */
    val placed = HashSet<String>()
    var images = 0; private set
    var chars = 0; private set

    /** Сколько знаков еще поместится; место ссылки занимает в памяти больше, чем в html. */
    private fun room(): Int { val r = limit - sb.length - placed.size * 75L; if (r <= 0) throw HtmlLimit(); return r.toInt() }

    /** На следующий текст или блок ссылаются под именем [id]; [nameless] - запомнить его первые слова. */
    fun mark(id: String, nameless: Boolean = false) {
        room(); if (!placed.add(id)) return
        marks += id; if (nameless) unnamed += id
        titles[id]?.let { expect = letters(it.title); level = minOf(it.level + 1, 6) }
    }

    /** Абзац или заголовок. */
    fun para(tag: String, attrs: String = "") {
        endPara(); room(); if (tag == "h1" || tag == "h2" || tag == "h3") endNote()
        leafAt = sb.length; leaf = tag; full = marks.isNotEmpty()
        sb.append('<').append(tag); id(); sb.append(attrs).append('>'); moreIds()
    }

    fun endPara() {
        val tag = leaf ?: run { breaks = 0; return }
        while (have.isNotEmpty()) sb.append("</").append(have.removeAt(have.size - 1).name).append('>')
        want.removeAll { !it.outside }; breaks = 0; leaf = null
        if (!full) { sb.setLength(leafAt); return }   // пустой абзац, на который никто не ссылается
        var end = tag
        val text = if (expect.isEmpty() && unnamed.isEmpty()) "" else label(sb.substring(sb.indexOf(">", leafAt) + 1).take(4000))
        if (text.isNotEmpty()) {
            for (id in unnamed) firstText[id] = if (text.length <= 80) text else ""
            unnamed.clear()
            val t = letters(text)
            if (expect.isNotEmpty()) {
                if (t.isNotEmpty() && (t == expect || t.length >= 3 && expect.startsWith(t))) {
                    if (tag == "p") { end = "h$level"; sb.replace(leafAt + 1, leafAt + 2, end) }
                    expect = expect.substring(t.length)
                } else expect = ""
            }
        }
        sb.append("</").append(end).append(">\n")
    }

    /** Граница абзаца по <br>. В ячейке и пункте списка текст стоит и без абзаца, следующий открывается здесь. */
    fun split() {
        endPara(); if (!inCell()) return
        while (have.isNotEmpty()) sb.append("</").append(have.removeAt(have.size - 1).name).append('>')
        para("p")
    }

    /** Обертка: ul, ol, li, blockquote, table, tr, td, th, aside, div. div виден, только если на него ссылаются. [lost] - закрывающего тега в книге нет. */
    fun open(tag: String, attrs: String = "", lost: Boolean = false) {
        endPara(); room(); if (tag == "aside") endNote()
        when (tag) {
            "li" -> closeUpTo("li", "ul", "ol")
            "tr" -> closeUpTo("tr", "table")
            "td", "th" -> { closeUpTo("td", "tr"); closeUpTo("th", "tr") }
        }
        if (boxes.size >= MAX_DEPTH) return
        val shown = tag != "div" || marks.isNotEmpty() || attrs.isNotEmpty()
        boxes += Box(tag, shown, lost)
        if (shown) { sb.append('<').append(tag); id(); sb.append(attrs).append('>'); if (tag !in noText) moreIds() }
    }

    fun close(tag: String) {
        val i = boxes.indexOfLast { it.tag == tag }; endPara(); if (i < 0) return
        // </div> внутри ячейки не закрывает таблицу, в которой она лежит
        if (tag !in tableTags && (i + 1 until boxes.size).any { boxes[it].tag == "td" || boxes[it].tag == "th" }) return
        while (boxes.size > i) pop()
    }

    /** Незакрытая сноска кончается у следующей сноски или главы: остаток книги в нее не уходит. */
    private fun endNote() { val i = boxes.indexOfFirst { it.note }; if (i >= 0) while (boxes.size > i) pop() }

    private fun closeUpTo(tag: String, vararg stop: String) {
        val i = boxes.indexOfLast { it.tag == tag }; if (i >= 0 && i > boxes.indexOfLast { it.tag in stop }) while (boxes.size > i) pop()
    }
    private fun pop() { val b = boxes.removeAt(boxes.size - 1); if (b.shown) sb.append("</").append(b.tag).append(">\n") }

    /** Конец файла внутри книги: все открытое закрывается. */
    fun closeAll() { endPara(); while (boxes.isNotEmpty()) pop(); want.clear() }

    /** Граница страницы: незакрытый жирный через нее не тянется. */
    fun page() { endPara(); want.clear() }

    /** strong, em, sup, sub, a. Тег выписывается перед первым текстом внутри, пустые пропадают. */
    fun inline(name: String, attrs: String = "") { if (want.size < 50) want += Inline(name, "<$name$attrs>", leaf == null) }
    fun endInline(name: String) {
        val i = want.indexOfLast { it.name == name }; if (i < 0) return
        val k = have.indexOf(want.removeAt(i)); if (k < 0) return
        while (have.size > k) sb.append("</").append(have.removeAt(have.size - 1).name).append('>')
    }

    /** Текст с сущностями как в исходнике. */
    fun text(s: String) {
        val r = room(); if (s.isBlank()) { if (leaf != null || inCell()) sb.append(' '); return }
        place()
        chars += s.length
        val end = sb.length + r   // "<" в html вчетверо длиннее, поэтому предел сверяется по ходу
        for (c in s) {
            if (sb.length >= end) throw HtmlLimit()
            when {
                c == '<' -> sb.append("&lt;")
                c == '>' -> sb.append("&gt;")
                c < ' ' && c != '\n' && c != '\t' && c != '\r' || c >= '\uFFFE' -> {}
                else -> sb.append(c)
            }
        }
    }

    /** key "" - картинка есть, показать нечего. alt как в книге: null - нет, "" - украшение. */
    fun img(key: String, alt: String?, attrs: String = "") {
        val text = alt?.let { attr(it.trim().take(ALT)) }
        if (key.length + (text?.length ?: 0) > room()) throw HtmlLimit()
        place(); images++
        sb.append("<img src=\"").append(attr(key)).append('"')
        if (text != null) sb.append(" alt=\"").append(text).append('"')
        sb.append(attrs).append("/>")
    }

    /** Два переноса подряд разделяют абзацы, один остается переносом. */
    fun br() { if (leaf != null || inCell()) breaks++ }
    fun hr() { endPara(); room(); while (marks.isNotEmpty()) sb.append("<a id=\"").append(attr(marks.removeAt(0))).append("\"></a>"); sb.append("<hr/>\n") }

    fun finish(): String { closeAll(); while (marks.isNotEmpty()) sb.append("<a id=\"").append(attr(marks.removeAt(0))).append("\"></a>"); return sb.append("</body></html>").toString() }

    private fun inCell() = boxes.lastOrNull()?.tag.let { it == "li" || it == "td" || it == "th" }

    /** Готовит место для текста: абзац, перенос, пропущенные id, строчные теги. */
    private fun place() {
        if (breaks > 1 && (leaf == "p" || leaf == null && inCell())) split()
        if (leaf == null && !inCell()) para("p")
        full = true
        if (breaks > 0) { sb.append("<br/>"); breaks = 0 }
        if (leaf == null) expect = ""
        var k = 0; while (k < have.size && k < want.size && have[k] === want[k]) k++
        while (have.size > k) sb.append("</").append(have.removeAt(have.size - 1).name).append('>')
        if (have.none { it.name == "a" }) moreIds()   // ссылка в ссылке ломает разбор: id подождет ее конца
        for (i in k until want.size) { sb.append(want[i].open); have += want[i] }
    }

    private fun id() { if (marks.isNotEmpty()) sb.append(" id=\"").append(attr(marks.removeAt(0))).append('"') }
    private fun moreIds() { while (marks.isNotEmpty()) sb.append("<a id=\"").append(attr(marks.removeAt(0))).append("\"></a>") }

    companion object {
        /** Знаков html: "Война и мир" это 3 млн. */
        const val MAX = 24_000_000
        private const val MAX_DEPTH = 200
        private const val ALT = 20_000
        /** Оглавление: названия до 300 знаков, на все вместе два миллиона (пункт считается за 40). */
        const val TITLE = 300; const val TITLES = 2_000_000; const val ENTRY = 40

        /** Значение атрибута в кавычках. Сущности остаются как в исходнике. */
        fun attr(s: String): String = s.replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
        private val tableTags = setOf("table", "tr", "td", "th")
        private val noText = setOf("ul", "ol", "table", "tr")
        private val tagRe = Regex("<[^<>]*>")   // до следующего <, иначе на строке из одних < проход квадратичный
        private val spaces = Regex("[\\s\u00A0]+")

        /** Текст без тегов и сущностей. */
        fun plain(html: String): String = Book.entityRe.replace(html.replace(tagRe, "")) { m -> runCatching { Book.entity(m.groupValues[1]) }.getOrNull() ?: m.value }
        fun label(html: String): String = plain(html).replace(spaces, " ").trim()
        private fun letters(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()

        /** Оглавление в виде nav.xhtml. */
        fun nav(toc: List<TocEntry>): String {
            if (toc.isEmpty()) return ""
            val sb = StringBuilder("<nav epub:type=\"toc\">"); val open = ArrayList<Int>()
            for (e in toc) {
                val level = e.level.coerceIn(0, 9)
                while (open.size > 1 && open.last() > level) { open.removeAt(open.size - 1); sb.append("</li></ol>") }
                if (open.isEmpty() || open.last() < level) { sb.append("<ol>"); open += level } else sb.append("</li>")
                sb.append("<li><a href=\"#").append(e.id).append("\">").append(e.title.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</a>")
            }
            repeat(open.size) { sb.append("</li></ol>") }
            return sb.append("</nav>").toString()
        }
    }
}

/** Пункт оглавления исходника: место в байтах текста. */
internal class TocPos(val title: String, val pos: Int, val level: Int)

/**
 * Html из mobi и старых pdb в простой html. Ссылки, оглавление и сноски там ведут на смещение в байтах, id в самом тексте нет.
 * [target] - куда ведет тег ссылки (-1 никуда), [image] - ключ картинки ("" - показать нечего, null - это не картинка),
 * [tocPage] - место страницы с оглавлением или -1: она заменяет [toc], если там меньше двух пунктов, а если главы уже есть, ее
 * ссылки (их дописывает calibre) вслух не читаются до первого своего текста. [files] - начала файлов книги.
 */
internal class HtmlCleaner(
    private val b: ByteArray, private val n: Int, private val dec: (Int, Int) -> String,
    private val target: (Tag) -> Int, private val image: (Tag) -> String?,
    private var toc: List<TocPos> = emptyList(), private val tocPage: Int = -1, private val files: List<Int> = emptyList(),
) {
    class Result(val html: String, val toc: String, val cut: Boolean, val empty: Boolean)
    private val places = java.util.TreeSet<Int>(); private val local = HashSet<String>()
    private val pages = java.util.TreeSet<Int>(); private var heads = 0; private var paras = 0; private var brs = 0; private var length = 0
    private val lost = HashSet<Int>()                              // незакрытые aside
    private var skipFrom = -1; private var skipTo = -1             // ссылки страницы оглавления, которые не читаются

    fun run(): Result {
        survey()
        toc = toc.filter { it.pos in 0 until n && it.pos !in skipFrom until skipTo }.sortedBy { it.pos }   // сортировка устойчивая: часть остается перед своей первой главой
        // Ни оглавления, ни заголовков: главами считаются страницы.
        val byPage = toc.size < 2 && heads < 2 && pages.size > 1
        for (t in toc) places += t.pos
        val starts = HashSet<Int>()   // страниц у словаря тысячи: соседние складываются в одну главу
        if (byPage) { var last = -n; for (p in pages) if (pages.size <= CHAPTERS || p - last >= n / CHAPTERS) { starts += p; last = p } }
        places += starts
        val out = HtmlOut(n, toc.groupBy { "m${it.pos}" }.mapValues { (id, t) -> TocEntry(t.take(20).joinToString("") { it.title }, id, t[0].level) })
        var cut = false
        try { walk(out, starts) } catch (e: HtmlLimit) { cut = true }
        val html = out.finish()
        val entries = if (byPage) starts.sorted().filter { "m$it" in out.firstText }.map { TocEntry(out.firstText.getValue("m$it"), "m$it", 0) }
            else toc.map { TocEntry(it.title, "m${it.pos}", it.level) }.filter { it.id in out.placed }
        return Result(html, HtmlOut.nav(entries), cut, out.chars == 0 && out.images == 0)
    }

    /** Первый проход: куда ведут ссылки, где страницы, как автор делил абзацы. */
    private fun survey() {
        pages += files.filter { it in 0 until n }.take(MANY)
        val links = ArrayList<TocPos>(); var from = -1; var to = -1; var titles = HtmlOut.TITLES
        val fileEnd = files.filter { it > tocPage }.minOrNull() ?: n; val asides = ArrayList<Int>()
        var tocFrom = -1; var tocTo = -1
        fun page(a: Int, e: Int): Boolean {
            if (tocPage < 0 || tocTo >= 0) return false
            if (tocFrom < 0 && e > tocPage) tocFrom = tocPage
            if (tocFrom >= 0 && a >= fileEnd) tocTo = fileEnd
            return tocFrom >= 0 && tocTo < 0
        }
        // Пропускается сплошной ряд абзацев со ссылками. Текст вне ссылок или картинка это уже книга: дальше ничего не выбрасывать,
        // даже если конца у страницы нет. Ссылка кончается вместе с абзацем, иначе потерянный </a> забрал бы остаток книги.
        var inLink = false; var linked = false; var count = 0; var head = 0; var own = false; var end = -1; var done = 0   // [end], [done] - конец последнего абзаца со ссылкой и сколько их до него
        MarkupScan(b, n, dec).run({ a, e, _ ->
            for (i in a until e) if (b[i].toInt() and 0xC0 != 0x80) length++
            if (page(a, e) && !own && !inLink) dec(a, e).let { s ->
                if (count == 0) { head += s.count { it.isLetterOrDigit() }; if (head > 60) own = true }
                else if (s.any { it.isLetter() } || !linked && s.any { it.isDigit() }) own = true   // цифры рядом со ссылкой это номер страницы
            }
        }) { a, e, t ->
            val inToc = page(a, e)
            if (inToc && !own) when (t.name) {
                "a" -> if (!t.close) inLink = target(t) in 0 until n else { if (inLink) { count++; linked = true }; inLink = false }
                "img", "image", "svg" -> own = true
                in rows -> { if (linked) { end = if (t.close || t.name == "br") e else a; done = count }; linked = false; inLink = false }
            }
            if (tocTo >= 0 && !own) { if (linked) { end = tocTo; done = count }; own = true }
            when (t.name) {
                "a" -> if (!t.close) {
                    to = target(t); from = e
                    if (to in 0 until n) places.few(to) else t["href"]?.takeIf { it.startsWith("#") && it.length in 2..300 }?.let { local.few(it.substring(1)) }
                } else {
                    if (inToc && to in 0 until n && from in 0..a && a - from < 2000) HtmlOut.label(dec(from, a)).take(HtmlOut.TITLE).takeIf { it.isNotEmpty() }?.let { titles -= it.length + HtmlOut.ENTRY; if (titles > 0) links += TocPos(it, to, 0) }
                    to = -1
                }
                "mbp:pagebreak" -> { pages.few(e); if (inToc && a > tocPage) tocTo = a }
                "h1", "h2", "h3", "h4", "h5", "h6" -> if (!t.close) heads++
                "p", "div" -> if (!t.close) paras++
                "br" -> if (!t.close) brs++
                "aside" -> if (!t.close) { if (!t.empty && asides.size < MANY) asides += a } else if (asides.isNotEmpty()) asides.removeAt(asides.size - 1)
                "body" -> { asides.forEach { lost.few(it) }; asides.clear() }
            }
            e
        }
        asides.forEach { lost.few(it) }
        if (!own && linked) { end = n; done = count }
        if (toc.size > 1 && done > 1 && end > tocFrom) { skipFrom = tocFrom; skipTo = end }
        if (toc.size < 2 && links.size > 1) toc = links.distinctBy { it.pos }
    }

    private fun <T> MutableSet<T>.few(x: T) { if (size < MANY) add(x) }

    private fun walk(out: HtmlOut, starts: Set<Int>) {
        val brPara = brs > 3 * (paras + heads + 1) && length / brs >= 100   // текст, где абзацы разделены только <br>; у стихов строки короче
        val at = places.toIntArray(); var k = 0; val scan = MarkupScan(b, n, dec); var denied = 0
        fun mark(before: Int) { while (k < at.size && at[k] < before) { val p = at[k++]; out.mark("m$p", p in starts) } }
        scan.run({ a, e, cdata ->
            if (a in skipFrom until skipTo) return@run
            var from = a
            while (k < at.size && at[k] < e) {
                var p = maxOf(at[k], from); val low = maxOf(from, p - 3); while (p > low && b[p].toInt() and 0xC0 == 0x80 && b[p - 1] < 0) p--   // не посреди знака UTF-8
                if (p > from) out.text(dec(from, p)); from = p; mark(at[k] + 1)
            }
            dec(from, e).let { out.text(if (cdata) it.replace("&", "&amp;") else it) }
        }) { a, e, t ->
            // Места внутри пропущенного переходят на то, что стоит за ним.
            if (a in skipFrom until skipTo) { out.closeAll(); mark(skipTo); return@run skipTo }
            var next = e
            val whole = t.name in dropped || t.name == "svg"; val skip = !t.close && !t.empty && (whole || "pagebreak" in (t["type"] ?: "") || "pagebreak" in (t["role"] ?: ""))
            // Между <head> без пары и чужим </head> бывает целая глава.
            if (skip && denied < 20) scan.after(t.name, e, if (whole) Int.MAX_VALUE else 1000).let { if (it > 0 && scan.has("<body", e, it)) denied++ else if (it > 0) next = it }
            mark(next)
            if (skip && next > e) { if (t.name == "svg") svg(out, e, next); return@run next }
            if (!t.close) for (id in listOfNotNull(t["id"], if (t.name == "a") t["name"] else null)) if (id in local) out.mark(id)
            when (t.name) {
                "p", "h1", "h2", "h3", "h4", "h5", "h6", "dt", "dd", "pre", "caption", "figcaption" ->
                    if (t.close) out.endPara() else if (!t.empty) out.para(if (t.name[0] == 'h') t.name else "p", hidden(t))
                "div", "center", "section", "article", "header", "footer", "main", "figure", "nav", "dl" -> if (t.close) out.close("div") else if (!t.empty) out.open("div", hidden(t))
                "aside" -> if (t.close) out.close("aside") else if (!t.empty) out.open("aside", type(t) + hidden(t), a in lost)
                "blockquote", "ul", "ol", "li", "table", "tr", "td", "th" -> if (t.close) out.close(t.name) else if (!t.empty) out.open(t.name, type(t))
                "br" -> if (!t.close) { if (brPara || newPara(e)) out.split() else out.br() }   // <br></br> это один перенос
                "hr" -> if (!t.close) out.hr()
                "mbp:pagebreak" -> out.page()
                "body", "html" -> out.closeAll()
                "b", "strong" -> style(out, "strong", t)
                "i", "em", "cite", "dfn" -> style(out, "em", t)
                "sup", "sub" -> style(out, t.name, t)
                "a" -> if (t.close) out.endInline("a") else if (!t.empty) {
                    val p = target(t); val to = if (p in 0 until n) "m$p" else t["href"]?.takeIf { it.startsWith("#") }?.substring(1)?.takeIf { it in local }
                    if (!to.isNullOrEmpty()) out.inline("a", type(t) + " href=\"#${HtmlOut.attr(to)}\"")
                }
                "img", "image" -> if (!t.close) image(t)?.let { out.img(it, t["alt"], type(t)) }
            }
            next
        }
        while (k < at.size) out.mark("m${at[k++]}")
    }

    /** После переноса реплика или отступ из неразрывных пробелов: это новый абзац, хотя <br> один. */
    private fun newPara(e: Int): Boolean {
        val s = dec(e, minOf(n, e + 24)).replace("&nbsp;", "\u00A0").let { if ('&' in it) HtmlOut.plain(it) else it }
        val i = s.indexOfFirst { !it.isWhitespace() }
        return i >= 0 && (s[i] in "-–—" && s.getOrNull(i + 1)?.isWhitespace() == true || s.take(i).count { it == '\u00A0' } > 2)
    }

    private fun style(out: HtmlOut, name: String, t: Tag) { if (t.close) out.endInline(name) else if (!t.empty) out.inline(name) }
    private fun hidden(t: Tag) = if (t["hidden"] != null) " hidden=\"hidden\"" else ""
    private fun type(t: Tag) = listOf("epub:type", "role", "aria-hidden").joinToString("") { k -> t[k]?.let { " $k=\"${HtmlOut.attr(it.take(100))}\"" } ?: "" }

    /** Обертка svg вокруг обычной картинки. Чистый рисунок показать нечем, остается подпись. */
    private fun svg(out: HtmlOut, from: Int, to: Int) {
        var key: String? = null; var alt: String? = null; var title = -1
        MarkupScan(b, to, dec).run(from, { _, _, _ -> }) { a, e, t ->
            if (t.name == "image" && !t.close && key.isNullOrEmpty()) key = image(t)
            if (t.name == "title") { if (!t.close) title = e else if (title in 0..a) { alt = HtmlOut.label(dec(title, a)); title = -1 } }
            e
        }
        out.img(key ?: "", alt?.takeIf { it.isNotEmpty() })
    }

    private companion object { const val MANY = 200_000; const val CHAPTERS = 300; val rows = setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "ul", "ol", "tr", "table", "blockquote", "br", "hr", "mbp:pagebreak", "body"); val dropped = setOf("head", "title", "style", "script", "guide", "video", "audio", "metadata") }
}

/** Похоже ли начало текста на html. */
internal fun looksHtml(b: ByteArray, n: Int): Boolean {
    val s = String(b, 0, minOf(n, 8192), Charsets.ISO_8859_1).lowercase()
    return "<html" in s || "<body" in s || Regex("</(p|div|h[1-6]|b|i)>").findAll(s).take(3).count() == 3
}
