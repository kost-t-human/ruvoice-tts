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
internal class TocPoint(val title: String, val file: String, val id: String?, val level: Int) {
    val key get() = if (id == null) file else "$file#$id"
}

/** Начало страницы бумажного издания: абзац и место в нем. [key] - "файл#id", если на него ведет список страниц, [label] - номер из
 *  самой метки. */
internal class PageMark(val key: String?, val label: String?, var para: Int, var at: Int)

internal object EpubToc {
    private val tocRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*\\b(doc-)?toc\\b")
    private val otherRe = Regex("epub:type\\s*=\\s*[\"'][^\"']*\\b(landmarks|page-list|lo[aivt])\\b")
    private val listRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*\\b(page-list|doc-pagelist)\\b")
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
        return links(file, toks, navs.firstOrNull { tocRe.containsMatchIn(toks[it]) } ?: navs.firstOrNull { !otherRe.containsMatchIn(toks[it]) } ?: return emptyList())
    }

    /** Страницы бумажного издания из nav.xhtml: номер и его место. */
    fun navPages(file: String, html: String): List<TocPoint> {
        val toks = tokenize(html)
        return links(file, toks, toks.indices.firstOrNull { toks[it].startsWith("<nav") && listRe.containsMatchIn(toks[it]) } ?: return emptyList())
    }

    private fun links(file: String, toks: BookParser.Tokens, from: Int): List<TocPoint> {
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

    /** Номер страницы без слов вокруг: "Page 12." и "[стр. 12]" - "12"; непохожее на номер остается как есть, пусто - номера нет. */
    fun pageLabel(s: String): String = s.replace(spaces, " ").trim().let { t -> labelRe.matchEntire(t)?.groupValues?.get(1) ?: t }
    private val labelRe = Regex("[^\\p{L}\\d]*(?:(?:page|pg|p|страница|стр|с)\\.?\\s*)?(\\d+|[ivxlcdm]+)[^\\p{L}\\d]*", RegexOption.IGNORE_CASE)

    /** toc.ncx: navPoint в navMap, вложенность по ним же; pageList - только с [item] "pagetarget". */
    fun ncx(file: String, xml: String, item: String = "navpoint"): List<TocPoint> {
        val out = ArrayList<TocPoint>(); var depth = 0; var inText = false; val label = StringBuilder()
        for (t in tokenize(xml)) {
            if (!t.startsWith("<")) { if (inText) label.append(t); continue }
            val closing = t.startsWith("</")
            when (nameOf(t)?.substringAfter(':')) {
                item -> if (closing) depth-- else { depth++; label.setLength(0) }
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
    /** [end] - последний токен сноски, [lead] - последний из ее обратных ссылок в начале ([EpubNotes.wikiLead]) или -1. */
    class Block(val key: String, val end: Int, val lead: Int)
}

/**
 * Сноски без noteref. Размеченной (epub:type или role сноски) верим: это весь ее элемент. Остальные узнаем по номеру, для всех
 * одно правило ([cands]): метка стоит внутри текста, цель дальше нее, начинается с того же номера и не глава. Вместо номера
 * годится начало MediaWiki ([wikiLead]). Обратная
 * ссылка и имя (note, fn) его не заменяют. Из текста уходит только сам блок, больше - только в файле сносок ([noteFile]).
 * Потерять текст книги хуже, чем прочитать сноску вслух: сомнение - остается в книге.
 */
internal object EpubNotes {
    private const val MAX = 3000
    private const val SUPS = "⁰¹²³⁴⁵⁶⁷⁸⁹"
    private val markRe = Regex("[\\[\\(\\{]?([0-9]{1,4}|[$SUPS]{1,4}|[*∗†‡§]{1,4})[\\]\\)\\}]?[.\\)]?")
    // "linknote-2", "_ftn1", "MsoFootnoteText", но не notebook, keynote и fnt12
    private val nameRe = Regex("(^|[^A-Za-z]|Mso)(?i:(foot|end|link|side)?notes?|f(oo)?tn|fn)(?![a-z])")
    private val picTags = setOf("img", "image", "svg", "object", "embed")
    private val headTags = setOf("h1", "h2", "h3", "h4", "h5", "h6")

    /** Абзац метки: его id (сюда ведет обратная ссылка) и сколько в нем букв вне ссылок. */
    private class Place { val ids = HashSet<String>(); var letters = 0 }
    /** [weak] - голый номер через пробел и не в <sup> ("идите на 46") или после "№". [lead] - букв в абзаце до метки. */
    private class Ref(val file: String, val tok: Int, val pos: Long, val key: String, val mark: String, val weak: Boolean, val lead: Int, val place: Place)

    /** Возможная сноска: токены [start]..[end] файла, [mark] пуст у размеченной. [first] - место первой метки, [alone] - в блоке один номер,
     *  [follow] - за ней обычный текст, а не следующая цель, заголовок или конец, [inText] - метка внутри текста: в абзаце не меньше 20 букв вне ссылок. */
    private class Cand(val key: String, val start: Int, var end: Int, val mark: String, val first: Long, val refs: MutableList<Ref>, val size: Int = 0,
                       val alone: Boolean = false, val back: Boolean = false, val named: Boolean = false, val follow: Boolean = false, val inText: Boolean = true, val lead: Int = -1) {
        val number = mark.toIntOrNull()
    }

    /** Номер без скобок обычными цифрами или null, если это не метка сноски. */
    fun mark(s: String): String? = s.trim().takeIf { it.length <= 7 }?.let(markRe::matchEntire)?.groupValues?.get(1)
        ?.map { c -> SUPS.indexOf(c).let { if (it < 0) c else '0' + it } }?.joinToString("")

    /** [known] - цели noteref (их ведет EpubWalker), [toc] - места из оглавления: "файл#id" или "файл". */
    fun find(files: List<Pair<String, String>>, known: Set<String>, toc: Set<String>): Map<String, NoteMarks> {
        val refs = files.withIndex().flatMap { (i, f) -> refs(f.first, f.second, i * 10_000_000L) }.filter { it.key !in known }.groupBy { it.key.substringBefore('#') }
        if (refs.isEmpty()) return emptyMap()
        val sure = ArrayList<Pair<String, Cand>>(); val found = ArrayList<Pair<String, Cand>>(); var size = 0; var last = 0
        for ((i, f) in files.withIndex()) {
            val (file, html) = f; val wanted = refs[file] ?: continue; val base = i * 10_000_000L
            val toks = tokenize(html); val chapters = HashSet<Int>()
            val (typed, cs) = cands(file, toks, wanted.groupBy { it.key }, toc, base, chapters).partition { it.mark.isEmpty() }
            val all = inOrder(cs)
            val ok = if (noteFile(toks, all, base, chapters, last)) all.also { l -> last = l.last { it.number != null }.number!! } else blocks(all)
            for (c in ok) size += size(toks, c.start, c.end)
            typed.mapTo(sure) { file to it }; ok.mapTo(found) { file to it }
        }
        // Больше четверти книги - это сам текст (афоризмы, задачник, игра), а не сноски.
        if (size > 0 && size * 4L > files.sumOf { f -> tokenize(f.second).let { size(it, 0, it.size - 1) }.toLong() }) found.clear()
        val out = HashMap<String, NoteMarks>()
        for ((file, c) in sure + found) {
            out.getOrPut(file, ::NoteMarks).blocks[c.start] = NoteMarks.Block(c.key, c.end, c.lead)
            for (r in c.refs) out.getOrPut(r.file, ::NoteMarks).refs[r.tok] = c.key
        }
        return out
    }

    /** По одному блоку. Без обратной ссылки - только если за блоком не идет обычный текст ("1. Введение" - раздел) и таких в файле
     *  три и больше или она так названа. */
    private fun blocks(all: List<Cand>): List<Cand> {
        val ok = all.filter { !it.alone && it.size <= MAX && (it.back || !it.follow) }
        return ok.filter { it.back || it.named || ok.size >= 3 }
    }

    /** Файл сносок: с начала номера подряд, у каждого метка в другом файле, сами сноски короткие, чаще в один абзац. Тогда каждая продолжается до
     *  следующей, но не дальше заголовка, картинки и места из оглавления, а последняя берет только свой блок. */
    private fun noteFile(toks: BookParser.Tokens, cs: List<Cand>, base: Long, chapters: Set<Int>, last: Int): Boolean {
        val nums = cs.mapNotNull { it.number }; var n = last
        if (nums.isEmpty() || nums.size < 3 && (last == 0 || nums[0] != last + 1) || !nums.all { x -> (x == n + 1 || x == 1).also { n = x } }) return false
        if (cs.any { it.first >= base } || size(toks, 0, cs[0].start) > 100) return false
        var long = 0
        val ends = cs.mapIndexed { i, c ->
            val next = cs.getOrNull(i + 1)?.start ?: toks.size
            val to = (c.end + 1 until next).firstOrNull { it in chapters || opens(toks[it]).let { t -> t in picTags || t in headTags } } ?: next
            val paras = paraEnds(toks, c.end + 1, to)
            val own = if (c.alone) 1 else 0; val tail = i == cs.size - 1
            if (!tail && paras.size > own) long++
            // за последней может идти "Об авторе" обычным абзацем
            paras.take(if (tail) own else paras.size).lastOrNull() ?: if (c.alone) return false else c.end
        }
        // у большинства по нескольку абзацев - это разделы
        if (long * 2 > cs.size || cs.indices.sumOf { size(toks, cs[it].start, ends[it]) } >= 1500 * cs.size) return false
        for ((i, c) in cs.withIndex()) c.end = ends[i]
        return true
    }

    /** Концы абзацев с текстом среди токенов [from] до [to]. */
    private fun paraEnds(toks: BookParser.Tokens, from: Int, to: Int): List<Int> {
        val out = ArrayList<Int>(); var open = false
        for (j in from until to) if (!toks[j].startsWith("<")) open = open || !blank(toks[j]) else if (open && nameOf(toks[j]) in blockTags) { out += j; open = false }
        return out
    }

    /** Цели стоят в порядке меток, редкий сбой не в счет; иначе это не сноски. Со звездочками порядка не ждем: примечания
     *  автора и нумерованные комментарии бывают в одном файле. */
    private fun inOrder(cs: List<Cand>): List<Cand> {
        val nums = cs.filter { it.number != null }; val run = ArrayList<Long>(); var kept = 0; var last = 0   // run - хвосты возрастающих цепочек
        for (c in nums) {
            if (c.number!! <= last) { kept += run.size; run.clear() }   // нумерация с начала - новый счет
            last = c.number
            val i = run.binarySearch(c.first).let { if (it < 0) -it - 1 else it }; if (i == run.size) run += c.first else run[i] = c.first
        }
        kept += run.size
        return if (if (nums.size < 5) kept == nums.size else kept * 10 >= nums.size * 7) cs else cs - nums.toSet()
    }

    /** Короткие ссылки файла: метка из цифр или знаков сносок. */
    private fun refs(file: String, html: String, base: Long): List<Ref> {
        if ("href" !in html) return emptyList()
        val out = ArrayList<Ref>(); var place = Place(); var last = ' '; var space = false   // последний знак абзаца перед ссылкой и был ли пробел
        var a = -1; var key: String? = null; val label = StringBuilder(); var before = ' '; var apart = false; var sup = 0
        for ((i, tok) in tokenize(html).withIndex()) {
            if (!tok.startsWith("<")) {
                val t = unent(tok)   // "на&#160;<a": это пробел, а не буква
                if (a >= 0) label.append(t) else place.letters += t.count { it.isLetter() }
                for (c in t) if (c.isWhitespace()) space = true else { last = c; space = false }
                continue
            }
            val name = nameOf(tok) ?: continue; val closing = tok.startsWith("</")
            if (name in blockTags) { place = Place(); last = ' '; space = false }
            if (name == "sup") { if (closing) sup-- else { sup++; apart = false } }
            if (!closing) idOf(tok, name)?.let { place.ids += "$file#$it" }
            if (name != "a") continue
            if (closing) {
                val s = label.toString().trim(); val bare = s.firstOrNull() in '0'..'9'; val m = mark(s)
                // голый номер первым в абзаце - номер пункта или задачи, не метка
                if (a >= 0 && m != null && !(bare && before == ' ')) out += Ref(file, a, base + a, key!!, m, before in "№#" || bare && apart, place.letters, place)
                a = -1
            } else if (!tok.endsWith("/>") && !BookParser.norefRe.containsMatchIn(tok)) {
                key = hrefRe.find(tok)?.let { noteKey(file, it.groupValues[1]) } ?: continue
                a = i; label.setLength(0); before = last; apart = space && sup <= 0
            }
        }
        return out
    }

    /** Цели ссылок [wanted] в файле, похожие на сноски, по порядку. В [chapters] - блоки, с которых начинаются пункты оглавления. */
    private fun cands(file: String, toks: BookParser.Tokens, wanted: Map<String, List<Ref>>, toc: Set<String>, base: Long, chapters: MutableSet<Int>): List<Cand> {
        val at = LinkedHashMap<String, Int>()   // ключ -> токен с этим id
        if (file in toc) chapters += (maxOf(0, toks.indexOfFirst { opens(it) == "body" }) until toks.size).firstOrNull { !toks[it].startsWith("<") && !blank(toks[it]) } ?: 0
        for ((i, t) in toks.withIndex()) {
            val key = "$file#" + (idOf(t, opens(t) ?: continue) ?: continue)
            if (key in wanted && key !in at) at[key] = i
            if (key in toc) chapters += blockOf(toks, i)
        }
        val out = ArrayList<Cand>(); val stops = (at.values + chapters).toSet()
        for ((key, i) in at) {
            val refs = wanted.getValue(key); val prev = out.lastOrNull()
            if (BookParser.noteTypeRe.containsMatchIn(toks[i]) && !BookParser.wrapRe.containsMatchIn(toks[i])) {
                val end = elemEnd(toks, i); if (end > i) out += Cand(key, i, end, "", 0, refs.toMutableList()); continue
            }
            val start = blockOf(toks, i); val end = if (start < 0) -1 else elemEnd(toks, start); if (end < 0) continue
            if (prev != null && start <= prev.end) { prev.refs += refs; continue }   // второй id того же блока или место внутри него
            val text = text(toks, start, end); val inside = start..end
            // место из оглавления, картинка или заголовок со словами: это глава или рисунок
            if (inside.any { it in chapters || opens(toks[it]).let { t -> t in picTags || t in headTags && mark(text(toks, it, elemEnd(toks, it))) == null } }) continue
            val ids = inside.filter { opens(toks[it]) == "a" }.mapNotNull { j -> hrefRe.find(toks[j])?.let { noteKey(file, it.groupValues[1]) } }
            val back = refs.any { r -> ids.any { it in r.place.ids } }
            val lead = wikiLead(file, toks, start, end, refs)
            val near = refs.filter { it.pos < base + start && (lead >= 0 || startsWith(text, it.mark)) }
            val follow = plainTextAfter(toks, end, stops)
            // слабой нужны 20 букв до нее, а не вокруг: "Задача 5. Поезд вышел..." - номер задачи
            val good = near.firstOrNull { if (it.weak) back && !follow && it.lead >= 20 else it.place.letters >= 20 }; val r = good ?: near.firstOrNull { !it.weak } ?: continue
            val named = nameRe.containsMatchIn(key.substringAfter('#')) || nameRe.containsMatchIn(Book.attr(toks[start], "class").orEmpty())
            // "см. прим. 5" - не метка, хотя ведет на настоящую сноску
            val marks = if (back) refs else refs.filter { !it.weak }
            out += Cand(key, start, end, r.mark, r.pos, marks.toMutableList(), size(toks, start, end), mark(text) != null, back, named, follow, good != null, lead)
        }
        // "Глава [1]", "[1]" отдельной строкой и "на 46" - не метки, но "- Да[5]." среди настоящих меток того же ряда - метка
        val (sure, short) = out.partition { it.inText }
        return (if (sure.size >= short.size * 3) sure + short else sure).sortedBy { it.start }
    }

    /** Начало сноски MediaWiki: "↑" или "^" ссылкой на свою метку, а если меток несколько - "↑ 1,0 1,1", "^ a b" или просто "1 2",
     *  где на них ведут номера и буквы. Токен, где кончилась последняя такая ссылка; -1 - начало другое или дальше пусто. */
    private fun wikiLead(file: String, toks: BookParser.Tokens, start: Int, end: Int, refs: List<Ref>): Int {
        var arrow = false; var links = 0; var last = -1; var j = start
        while (j <= end) {
            val t = toks[j]; val href = if (opens(t) == "a") hrefRe.find(t) else null
            if (href != null) {
                val e = elemEnd(toks, j); val key = noteKey(file, href.groupValues[1]); val s = if (e < 0) "" else text(toks, j, e)
                if (!backRe.matches(s) || refs.none { key in it.place.ids }) break
                arrow = arrow || s in ARROWS; links++; last = e; j = e
            } else if (!t.startsWith("<") && !blank(t)) { if (links == 0 && !arrow && unent(t).trim() in ARROWS) arrow = true else break }
            j++
        }
        return if ((arrow && links > 0 || links > 1) && (last..end).any { !toks[it].startsWith("<") && !blank(toks[it]) }) last else -1
    }
    private val ARROWS = setOf("↑", "^")
    private val backRe = Regex("[↑^]|\\d{1,3}([.,]\\d{1,3})?|\\p{L}{1,2}")

    /** Пустой текст, "&#160;" тоже. */
    private fun blank(t: String) = t.isBlank() || unent(t).isBlank()
    private fun opens(t: String) = if (t.startsWith("<") && !t.startsWith("</")) nameOf(t) else null
    /** Знаков текста без пробелов и разметки. */
    private fun size(toks: BookParser.Tokens, from: Int, to: Int) = (from..to).sumOf { j -> if (toks[j].startsWith("<")) 0 else toks[j].count { !it.isWhitespace() } }

    /** Блок, который открывает токен с id: сам тег, блок сразу за пустым якорем или абзац, где якорь стоит до текста; -1 - нет. */
    private fun blockOf(toks: BookParser.Tokens, i: Int): Int {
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

    /** За блоком идет обычный текст, а не следующая сноска, заголовок или конец файла: похоже на главу, а не на список сносок. */
    private fun plainTextAfter(toks: BookParser.Tokens, end: Int, idToks: Set<Int>): Boolean {
        for (j in end + 1 until toks.size) {
            val t = toks[j]
            if (!t.startsWith("<")) { if (!blank(t)) return true }
            else if (j in idToks || nameOf(t) in headTags) return false
        }
        return false
    }

    private fun startsWith(text: String, mark: String): Boolean {
        val s = text.trimStart('[', '(', '{', ' ').let { s -> s.map { c -> SUPS.indexOf(c).let { if (it < 0) c else '0' + it } }.joinToString("", limit = 8) }
        if (!s.startsWith(mark)) return false
        val next = s.getOrNull(mark.length) ?: return true
        return if (mark[0].isDigit()) !next.isDigit() && (!next.isLetter() || next.isUpperCase()) else next != mark[0]
    }

    private fun text(toks: BookParser.Tokens, start: Int, end: Int): String {
        val sb = StringBuilder()
        for (j in start..end) { if (!toks[j].startsWith("<")) sb.append(toks[j]) else if (nameOf(toks[j]) in blockTags) sb.append(' '); if (sb.length > 2 * MAX) break }
        return unent(sb.toString()).trim()
    }
}
