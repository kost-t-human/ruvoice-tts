package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import ru.kost.ruvoice.book.BookParser.blockTags
import ru.kost.ruvoice.book.BookParser.elemEnd
import ru.kost.ruvoice.book.BookParser.hrefRe
import ru.kost.ruvoice.book.BookParser.idOf
import ru.kost.ruvoice.book.BookParser.nameOf
import ru.kost.ruvoice.book.BookParser.noteKey
import ru.kost.ruvoice.book.BookParser.tokenize
import ru.kost.ruvoice.book.BookParser.unent

/** Пункт оглавления epub: файл в архиве, id места в нем (null - начало файла), вложенность с нуля. */
internal class TocPoint(val title: String, val file: String, val id: String?, val level: Int)

internal object EpubToc {
    private val tocRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*\\b(doc-)?toc\\b")
    private val otherRe = Regex("epub:type\\s*=\\s*[\"'][^\"']*\\b(landmarks|page-list|lo[aivt])\\b")
    private val srcRe = Regex("\\bsrc\\s*=\\s*[\"']([^\"']*)")
    private val spaces = Regex("\\s+")

    private fun point(title: CharSequence, src: String, from: String, level: Int): TocPoint {
        val path = src.substringBefore('#')
        val file = if (path.isEmpty()) from else Book.normalize(BookParser.dirOf(from) + BookParser.urlDecode(path))
        // "+" в id - это плюс, а URLDecoder сделал бы из него пробел
        val id = src.substringAfter('#', "").ifEmpty { null }?.let { BookParser.urlDecode(it.replace("+", "%2B")) }
        return TocPoint(unent(title.toString()).replace(spaces, " ").trim(), file, id, level)
    }

    /** nav.xhtml: только nav с типом toc (landmarks и page-list - не главы), вложенность по ol. */
    fun nav(file: String, html: String): List<TocPoint> {
        val toks = tokenize(html); val navs = toks.indices.filter { toks[it].startsWith("<nav") }
        val from = navs.firstOrNull { tocRe.containsMatchIn(toks[it]) } ?: navs.firstOrNull { !otherRe.containsMatchIn(toks[it]) } ?: return emptyList()
        val to = elemEnd(toks, from).let { if (it < 0) toks.size - 1 else it }
        val out = ArrayList<TocPoint>(); var depth = 0; var href: String? = null; val label = StringBuilder()
        for (i in from..to) {
            val t = toks[i]
            if (!t.startsWith("<")) { if (href != null) label.append(t); continue }
            val closing = t.startsWith("</")
            when (nameOf(t)) {
                "ol", "ul" -> if (closing) depth-- else depth++
                "a" -> if (!closing) { href = hrefRe.find(t)?.groupValues?.get(1); label.setLength(0) }
                    else { href?.let { out += point(label, it, file, maxOf(0, depth - 1)) }; href = null }
            }
        }
        return out
    }

    /** toc.ncx: navPoint в navMap, вложенность по ним же; pageList не берется. */
    fun ncx(file: String, xml: String): List<TocPoint> {
        val out = ArrayList<TocPoint>(); var depth = 0; var inText = false; val label = StringBuilder()
        for (t in tokenize(xml)) {
            if (!t.startsWith("<")) { if (inText) label.append(t); continue }
            val closing = t.startsWith("</")
            when (nameOf(t)?.substringAfter(':')) {
                "navpoint" -> if (closing) depth-- else { depth++; label.setLength(0) }
                "text" -> inText = !closing && depth > 0
                "content" -> if (depth > 0 && !closing) srcRe.find(t)?.let { out += point(label, it.groupValues[1], file, depth - 1) }
            }
        }
        return out
    }
}

/** Сноски одного файла, найденные без epub:type: номера токенов ссылок -> ключ сноски и начал блоков -> блок сноски. */
internal class NoteMarks {
    val refs = HashMap<Int, String>()
    val blocks = HashMap<Int, Block>()
    /** [end] - последний токен сноски. */
    class Block(val key: String, val end: Int)
}

/**
 * Сноски EPUB2: `<a href="notes.html#n1">[1]</a>` без epub:type. Одной короткой ссылки мало ("F1", номера страниц,
 * оглавление цифрами), поэтому проверяются обе стороны. Ссылка: метка из цифр или знаков сносок, перед ней текст. Цель -
 * блок не длиннее [MAX] одного из двух видов:
 * 1. Явная сноска: ссылается обратно в абзац метки или названа сноской (id, class). Продолжается в следующих абзацах.
 * 2. Угаданная: начинается с того же номера. Из текста уходит только сам блок, и только если таких в файле три и больше,
 *    они стоят после ссылок и в их порядке ([guessed]).
 * Потерять текст книги хуже, чем прочитать сноску вслух: сомнение - остается в книге.
 */
internal object EpubNotes {
    private const val MAX = 3000
    private const val SUPS = "⁰¹²³⁴⁵⁶⁷⁸⁹"
    private val markRe = Regex("[\\[\\(\\{]?([0-9]{1,4}|[$SUPS]{1,4}|[*∗†‡§]{1,4})[\\]\\)\\}]?[.\\)]?")
    private val noteIdRe = Regex("note|f(oo)?tn|fn", RegexOption.IGNORE_CASE)   // "linknote-2", "_ftn1", class="footnote": цель названа сноской
    private val picTags = setOf("img", "image", "svg", "object", "embed")
    private val headTags = setOf("h1", "h2", "h3", "h4", "h5", "h6")

    /** [first] - метка стоит первой в абзаце, [ids] - id этого абзаца: сюда ведет обратная ссылка. [apart] - голый номер
     *  через пробел и не в <sup>: "идите на 46", "Глава 1". */
    private class Ref(val file: String, val tok: Int, val pos: Long, val key: String, val mark: String, val first: Boolean, val apart: Boolean, val ids: Set<String>) {
        /** Голые номера через одну пунктуацию ("Иванов,12,13"): указатель. */
        var chain = false
    }

    /** Возможная сноска: блок [start]..[end] файла, [size] знаков. [back] - ссылается обратно, [named] - названа сноской, [follow] - за ней не идет обычный текст.
     *  [stops] - места файла, куда ведут ссылки и оглавление: через них сноска не продолжается. */
    private class Cand(val key: String, val mark: String, val start: Int, var end: Int, val pos: Long, val refs: List<Ref>, val back: Boolean, val named: Boolean, val follow: Boolean,
                       val size: Int, val stops: Set<Int>) {
        val file get() = key.substringBefore('#')
        val number = mark.toIntOrNull()
        val first = refs.minOf { it.pos }
    }

    /** Номер без скобок обычными цифрами или null, если это не метка сноски. */
    fun mark(s: String): String? = s.trim().takeIf { it.length <= 7 }?.let(markRe::matchEntire)?.groupValues?.get(1)
        ?.map { c -> SUPS.indexOf(c).let { if (it < 0) c else '0' + it } }?.joinToString("")

    /** [known] - цели noteref (их ведет EpubWalker), [toc] - ключи "файл#id" оглавления: заголовок оттуда не сноска. */
    fun find(files: List<Pair<String, String>>, known: Set<String>, toc: Set<String>): Map<String, NoteMarks> {
        val order = files.withIndex().associate { (i, f) -> f.first to i * 10_000_000L }
        val refs = files.flatMap { (f, html) -> refs(f, html, order.getValue(f)) }.filter { it.key !in known }
        if (refs.isEmpty()) return emptyMap()
        val out = HashMap<String, NoteMarks>(); val html = files.toMap(); val toks = HashMap<String, List<String>>()
        val byFile = refs.groupBy { it.key.substringBefore('#') }.filterKeys { it in html }
        val cands = byFile.flatMap { (file, r) -> cands(file, toks.getOrPut(file) { tokenize(html.getValue(file)) }, r.groupBy { it.key }, toc, order) }
        // Ссылки из одной цели на другую: в сносках редкость, в книге-игре почти в каждом разделе.
        val at = cands.sortedBy { it.pos }; val keys = cands.associateBy { it.key }
        val cross = refs.mapNotNull { r ->
            val i = at.binarySearchBy(r.pos) { it.pos }.let { if (it < 0) -it - 2 else it }
            at.getOrNull(i)?.takeIf { r.pos <= it.pos - it.start + it.end && r.key in keys && r.key != it.key }
        }.toSet().size
        val tangled = cross * 5 > cands.size || cands.size < 5 && cross > 0
        // Не названные сносками занимают больше четверти книги: это сам текст (афоризмы, задачник), а не сноски.
        val bulk = cands.sumOf { if (it.named) 0 else it.size } * 4L > files.sumOf { it.second.length.toLong() }
        val (named, other) = cands.filter { !it.back }.partition { it.named }
        val clear = cands.filter { it.back && (it.named || !bulk) && !(tangled && cross * 2 > cands.size) } + if (tangled) emptyList() else inOrder(named)
        val ok = clear.groupBy { it.file }.flatMap { (file, cs) -> continued(toks.getValue(file), cs.sortedBy { it.start }) } + if (tangled || bulk) emptyList() else guessed(other)
        for (c in ok) {
            out.getOrPut(c.file, ::NoteMarks).blocks[c.start] = NoteMarks.Block(c.key, c.end)
            for (r in c.refs) out.getOrPut(r.file, ::NoteMarks).refs[r.tok] = c.key
        }
        return out
    }

    /** Угаданные по номеру: порядок верен и по книге, и по файлу, в файле их не меньше трех и мало за какой идет обычный
     *  текст ("1. Введение" со своими абзацами - раздел). */
    private fun guessed(cs: List<Cand>): List<Cand> = inOrder(cs).groupBy { it.file }.values.flatMap { f ->
        inOrder(f).takeIf { l -> l.size >= 3 && l.count { it.follow } * 2 >= l.size } ?: emptyList() }

    /** Сноски без обратной ссылки, если они идут в порядке меток (редкий сбой не в счет). Со звездочками порядка не
     *  ждем: примечания автора и нумерованные комментарии бывают в одном файле. */
    private fun inOrder(cs: List<Cand>): List<Cand> {
        val (nums, signs) = cs.partition { it.number != null }
        var kept = 0; val run = ArrayList<Long>(); var last = 0   // run - хвосты возрастающих цепочек, нумерация с начала - новый счет
        for (c in nums.sortedBy { it.pos }) {
            if (c.number!! <= last) { kept += run.size; run.clear() }
            last = c.number
            val i = run.binarySearch(c.first).let { if (it < 0) -it - 1 else it }
            if (i == run.size) run += c.first else run[i] = c.first
        }
        kept += run.size
        return signs + if (if (nums.size < 5) kept == nums.size else kept * 10 >= nums.size * 7) nums else emptyList()
    }

    /** Явные сноски файла по порядку. Абзацы между сносками 1 и 2 - продолжение первой, если метка второй стоит раньше их
     *  обеих. Названная сноской, за которой идет обычный текст, без такого соседа не сноска. */
    private fun continued(toks: List<String>, cs: List<Cand>): List<Cand> {
        val out = ArrayList<Cand>()
        for ((i, c) in cs.withIndex()) {
            val next = cs.getOrNull(i + 1)
            val more = if (!c.follow && next != null && (c.first > c.pos || next.first < c.pos) && c.number != null && next.number == c.number + 1) rest(toks, c.end, next.start, c.stops) else null
            val whole = more != null && text(toks, c.start, more).length <= MAX
            if (whole) c.end = more!!
            if (whole || c.back || c.follow || out.size >= 2 && out.last().number?.plus(1) == c.number) out += c
        }
        return out
    }

    private fun refs(file: String, html: String, base: Long): List<Ref> {
        if ("href" !in html) return emptyList()
        val out = ArrayList<Ref>(); val toks = tokenize(html)
        var ids = HashSet<String>(); var last = ' '; var space = false   // последний знак абзаца перед ссылкой и был ли пробел
        var a = -1; val label = StringBuilder(); var ok = false; var first = false
        var sup = 0; var apart = false
        var prev: Ref? = null; val gap = StringBuilder()   // прошлая ссылка абзаца и текст после нее
        for ((i, tok) in toks.withIndex()) {
            if (!tok.startsWith("<")) {
                val t = unent(tok)   // "на&#160;<a": это пробел, а не буква
                if (a >= 0) label.append(t) else gap.append(t)
                for (c in t) if (c.isWhitespace()) space = true else { last = c; space = false }
                continue
            }
            val name = nameOf(tok) ?: continue; val closing = tok.startsWith("</")
            if (name in blockTags) { ids = HashSet(); last = ' '; space = false; prev = null }
            if (name == "sup") { if (closing) sup-- else { sup++; apart = false } }
            if (closing) {
                if (name != "a" || a < 0) continue
                val key = noteKey(file, hrefRe.find(toks[a])!!.groupValues[1]); val s = label.toString().trim(); val m = mark(s)
                // первой в абзаце годится метка со скобками или звездочкой: просто число там - пункт оглавления
                val bare = s.firstOrNull() in '0'..'9'
                if (key != null && m != null && (ok || first && !bare)) out += Ref(file, a, base + a, key, m, first, bare && apart, ids).also { r ->
                    prev?.let { if (bare && sup == 0 && !toks[i - 1].startsWith("</sup") && gap.isNotBlank() && gap.all { it.isWhitespace() || it in ",;/|–—-()[]" }) { it.chain = true; r.chain = true } }
                    prev = r; gap.setLength(0)
                }
                a = -1
                continue
            }
            idOf(tok, name)?.let { ids.add("$file#$it") }
            if (name == "a" && !tok.endsWith("/>") && hrefRe.find(tok)?.groupValues?.get(1)?.contains('#') == true && !BookParser.norefRe.containsMatchIn(tok)) {
                a = i; label.setLength(0)
                ok = last != ' ' && last !in "№#"; first = last == ' '; apart = space && sup <= 0
            }
        }
        return out
    }

    /** Цели ссылок [wanted] в файле, похожие на сноски. */
    private fun cands(file: String, toks: List<String>, wanted: Map<String, List<Ref>>, toc: Set<String>, order: Map<String, Long>): List<Cand> {
        val out = ArrayList<Cand>(); val at = LinkedHashMap<String, Int>()   // ключ -> токен с этим id
        val stops = HashSet<Int>(); val chapters = HashSet<Int>()            // места, куда ведут ссылки и оглавление; блоки из оглавления
        for ((i, t) in toks.withIndex()) if (t.startsWith("<") && !t.startsWith("</")) {
            val key = "$file#" + (idOf(t, nameOf(t) ?: continue) ?: continue)
            if (key in wanted && key !in at) at[key] = i
            if (key in toc) chapters += blockOf(toks, i)
            if (key in wanted || key in toc) stops += i
        }
        for ((key, i) in at) {
            val start = blockOf(toks, i); if (start < 0 || start in chapters) continue
            var end = elemEnd(toks, start); if (end < 0) continue
            val named = noteIdRe.containsMatchIn(key.substringAfter('#') + " " + Book.attr(toks[start], "class").orEmpty())
            val heads = (start..end).filter { nameOf(toks[it]) in headTags && !toks[it].startsWith("</") }
            // Место из оглавления, заголовок и блок с заголовком внутри - глава. Заголовок из одного номера бывает и у сносок.
            if (stops.any { it != i && it in start..end } || heads.any { mark(text(toks, it, elemEnd(toks, it))) == null || it == start && !named }) continue
            val alone = mark(text(toks, start, end)) != null
            if (alone) {   // "<p id="fn1">1</p><p>Текст" - номер отдельным блоком, текст в следующих
                val e = rest(toks, end, toks.size, stops) ?: rest(toks, end, toks.size, stops, 1) ?: continue
                // в самой главе после последней сноски идет ее текст: без следующей сноски или конца обертки берем один абзац
                end = if (wanted.getValue(key).none { it.file == file } || bounded(toks, e, stops)) e else rest(toks, end, toks.size, stops, 1)!!
            }
            val text = text(toks, start, end); if (text.length > MAX) continue
            val here = order.getValue(file) + start; val follow = !plainTextAfter(toks, end, stops)
            val refs = wanted.getValue(key).filter { r -> named || !r.apart || !alone && follow && here > r.pos }
            // абзац с меткой в начале и сама сноска выглядят одинаково ("[1] ..."), сноска та, что стоит дальше
            val back = refs.any { r -> startsWith(text, r.mark).let { n -> (!r.first || n && here > r.pos) && backLink(toks, start, end, file, r, n, r.apart && !named) } }
            val num = refs.firstOrNull { r -> !r.first && !r.chain && (named || !r.apart) && startsWith(text, r.mark) && (file != r.file || heads.isEmpty() && start > r.tok) }
            val guess = num != null && !alone && here > refs.minOf { it.pos } && (start..end).none { nameOf(toks[it]) in picTags }
            if (back || num != null && named || guess) out += Cand(key, (num ?: refs[0]).mark, start, end, here, refs, back, named, follow, text.length, stops)
        }
        return out
    }

    /** Блок, который открывает токен с id: сам тег, блок сразу за пустым якорем или абзац, где якорь стоит до текста; -1 - нет. */
    private fun blockOf(toks: List<String>, i: Int): Int {
        if (nameOf(toks[i]) in blockTags) return i
        for (j in i + 1 until toks.size) {
            val t = toks[j]
            if (!t.startsWith("<")) { if (t.isBlank()) continue else break }
            if (nameOf(t) in blockTags && !t.startsWith("</") && !t.endsWith("/>")) return j
        }
        for (j in i - 1 downTo 0) {
            val t = toks[j]
            if (!t.startsWith("<")) { if (t.isBlank()) continue else return -1 }
            if (nameOf(t) in blockTags) return if (t.startsWith("</")) -1 else j
        }
        return -1
    }

    /** Конец последнего из блоков с текстом, идущих подряд за [end] до [to]: до заголовка, конца обертки, места из [stops],
     *  текста без блока или [max] блоков. null - таких нет или их больше, чем бывает в сноске. */
    private fun rest(toks: List<String>, end: Int, to: Int, stops: Set<Int>, max: Int = Int.MAX_VALUE): Int? {
        var j = end + 1; var last: Int? = null; var size = 0; var n = 0
        while (j < to && n < max) {
            val t = toks[j]; val name = if (t.startsWith("<")) nameOf(t) else null
            if (name == null) { if (t.isNotBlank() && !t.startsWith("<")) break }
            else if (j in stops || name in headTags) break
            else if (name in blockTags && name != "hr") {
                if (t.startsWith("</")) break
                val e = elemEnd(toks, j); if (e < 0 || e >= to || (j..e).any { it in stops || nameOf(toks[it]) in headTags }) break
                val len = text(toks, j, e).length
                if (len > 0) { size += len; n++; if (size > MAX) return null; last = e }
                j = e
            }
            j++
        }
        return last
    }

    /** Блок [end] последний в обертке или за ним следующее место из [stops]. */
    private fun bounded(toks: List<String>, end: Int, stops: Set<Int>): Boolean {
        for (j in end + 1 until toks.size) if (j in stops) return true else if (nameOf(toks[j]) in blockTags) return toks[j].startsWith("</") && nameOf(toks[j]) != "body"
        return false
    }

    /** За блоком идет обычный текст, а не следующая сноска, заголовок или конец файла: похоже на главу, а не на список сносок. */
    private fun plainTextAfter(toks: List<String>, end: Int, idToks: Set<Int>): Boolean {
        for (j in end + 1 until toks.size) {
            val t = toks[j]
            if (!t.startsWith("<")) { if (t.isNotBlank()) return true }
            else if (j in idToks || nameOf(t) in headTags) return false
        }
        return false
    }

    /** Ссылка блока на абзац метки, не на весь его текст ("<a>1. Название</a>" - заголовок главы). Она стоит на том же номере
     *  или не на метке ("↩", "назад"); без номера в начале блока [byNumber] - только не на метке, иначе это сам абзац с
     *  меткой, на который ссылается сноска. [strict] - только на номере. */
    private fun backLink(toks: List<String>, start: Int, end: Int, file: String, r: Ref, byNumber: Boolean, strict: Boolean): Boolean {
        for (j in start..end) {
            val t = toks[j]
            if (!t.startsWith("<a") || nameOf(t) != "a") continue
            if (noteKey(file, hrefRe.find(t)?.groupValues?.get(1) ?: continue) !in r.ids) continue
            val e = elemEnd(toks, j).let { if (it < 0) j else it }; val m = mark(text(toks, j, e))
            if (listOf(start to j, e to end).none { (a, b) -> text(toks, a, b).any { it.isLetterOrDigit() } }) continue
            if (m == null && !strict || byNumber && m == r.mark) return true
        }
        return false
    }

    private fun startsWith(text: String, mark: String): Boolean {
        val s = text.trimStart('[', '(', '{', ' ').let { s -> s.map { c -> SUPS.indexOf(c).let { if (it < 0) c else '0' + it } }.joinToString("", limit = 8) }
        if (!s.startsWith(mark)) return false
        val next = s.getOrNull(mark.length) ?: return true
        return if (mark[0].isDigit()) !next.isDigit() && (!next.isLetter() || next.isUpperCase()) else next != mark[0]
    }

    private fun text(toks: List<String>, start: Int, end: Int): String {
        val sb = StringBuilder()
        for (j in start..end) { if (!toks[j].startsWith("<")) sb.append(toks[j]) else if (nameOf(toks[j]) in blockTags) sb.append(' '); if (sb.length > 2 * MAX) break }
        return unent(sb.toString()).trim()
    }
}
