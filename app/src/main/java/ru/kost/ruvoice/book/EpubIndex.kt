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
 * оглавление цифрами), поэтому проверяются обе стороны. Ссылка: метка до 5 знаков из цифр или знаков сносок, перед ней
 * текст. Цель: блок не длиннее [MAX], который ссылается обратно в абзац метки или начинается с того же номера.
 */
internal object EpubNotes {
    private const val MAX = 3000
    private const val SUPS = "⁰¹²³⁴⁵⁶⁷⁸⁹"
    private val markRe = Regex("[\\[\\(\\{]?(\\d{1,4}|[$SUPS]{1,4}|[*∗†‡§]{1,4})[\\]\\)\\}]?[.\\)]?")
    private val headTags = setOf("h1", "h2", "h3", "h4", "h5", "h6")

    /** [first] - метка стоит первой в абзаце, [ids] - id этого абзаца: сюда ведет обратная ссылка. */
    private class Ref(val file: String, val tok: Int, val key: String, val mark: String, val first: Boolean, val ids: Set<String>)

    /** Номер без скобок обычными цифрами или null, если это не метка сноски. */
    fun mark(s: String): String? = s.trim().takeIf { it.length <= 5 }?.let(markRe::matchEntire)?.groupValues?.get(1)
        ?.map { c -> SUPS.indexOf(c).let { if (it < 0) c else '0' + it } }?.joinToString("")

    /** [known] - цели noteref (их ведет EpubWalker), [toc] - ключи "файл#id" оглавления: заголовок оттуда не сноска. */
    fun find(files: List<Pair<String, String>>, known: Set<String>, toc: Set<String>): Map<String, NoteMarks> {
        val refs = files.flatMap { (f, html) -> refs(f, html) }.filter { it.key !in known }
        if (refs.isEmpty()) return emptyMap()
        val out = HashMap<String, NoteMarks>(); val html = files.toMap(); val order = files.withIndex().associate { (i, f) -> f.first to i }
        for ((file, inFile) in refs.groupBy { it.key.substringBefore('#') }) {
            for ((key, block) in targets(file, html[file] ?: continue, inFile.groupBy { it.key }, toc, order)) {
                out.getOrPut(file, ::NoteMarks).blocks[block.first] = NoteMarks.Block(key, block.second)
                for (r in inFile) if (r.key == key) out.getOrPut(r.file, ::NoteMarks).refs[r.tok] = key
            }
        }
        return out
    }

    private fun refs(file: String, html: String): List<Ref> {
        if ("href" !in html) return emptyList()
        val out = ArrayList<Ref>(); val toks = tokenize(html)
        var ids = HashSet<String>(); var last = ' '; var space = false   // последний знак абзаца перед ссылкой и был ли пробел
        var a = -1; val label = StringBuilder(); var ok = false; var first = false
        for ((i, t) in toks.withIndex()) {
            if (!t.startsWith("<")) {
                if (a >= 0) label.append(t)
                for (c in t) if (c.isWhitespace()) space = true else { last = c; space = false }
                continue
            }
            val name = nameOf(t) ?: continue; val closing = t.startsWith("</")
            if (name in blockTags) { ids = HashSet(); last = ' '; space = false }
            if (closing) {
                if (name != "a" || a < 0) continue
                val key = noteKey(file, hrefRe.find(toks[a])!!.groupValues[1]); val s = unent(label.toString()).trim(); val m = mark(s)
                // первой в абзаце годится метка со скобками или звездочкой: просто число там - пункт оглавления
                if (key != null && m != null && (ok || first && !s.all { it.isDigit() })) out += Ref(file, a, key, m, first, ids)
                a = -1
                continue
            }
            idOf(t, name)?.let { ids.add("$file#$it") }
            if (name == "a" && !t.endsWith("/>") && hrefRe.find(t)?.groupValues?.get(1)?.contains('#') == true && !BookParser.norefRe.containsMatchIn(t)) {
                a = i; label.setLength(0)
                ok = last.isLetter() || last.isDigit() && !space || last in ".,!?…»”\"'’:;)]—–"; first = last == ' '
            }
        }
        return out
    }

    /** Блоки сносок файла: ключ -> (первый, последний токен). */
    private fun targets(file: String, html: String, wanted: Map<String, List<Ref>>, toc: Set<String>, order: Map<String, Int>): Map<String, Pair<Int, Int>> {
        val toks = tokenize(html); val found = LinkedHashMap<String, Pair<Int, Int>>()
        val at = LinkedHashMap<String, Int>()   // ключ -> токен с этим id
        for ((i, t) in toks.withIndex()) if (t.startsWith("<") && !t.startsWith("</")) idOf(t, nameOf(t) ?: continue)?.let { id -> "$file#$id".let { if (it in wanted) at.putIfAbsentCompat(it, i) } }
        val idToks = at.values.toSet()
        for ((key, i) in at) {
            val start = blockOf(toks, i); if (start < 0) continue
            var end = elemEnd(toks, start); if (end < 0) continue
            val head = nameOf(toks[start]) in headTags
            var text = text(toks, start, end)
            // "<h4 id="n1">1</h4><p>Текст" - номер отдельным блоком, текст в следующем
            if (mark(text) != null) {
                end = nextBlock(toks, end) ?: continue
                text = text(toks, start, end)
            } else if (head) continue
            if (head && key in toc || text.length > MAX || idToks.any { it != i && it in start..end }) continue
            val refs = wanted.getValue(key)
            val byNumber = refs.any { !it.first && startsWith(text, it.mark) }
            val follow = !plainTextAfter(toks, end, idToks)
            val back = refs.any { r ->
                val number = startsWith(text, r.mark)
                // абзац с меткой в начале и сама сноска выглядят одинаково ("[1] ..."), сноска та, что стоит дальше
                val later = !r.first || number && (order.getValue(file) > order.getValue(r.file) || file == r.file && start > r.tok)
                later && backLink(toks, start, end, file, r.ids, number)
            }
            if (back && (!head || follow) || byNumber && follow) found[key] = start to end
        }
        return found
    }

    private fun MutableMap<String, Int>.putIfAbsentCompat(k: String, v: Int) { if (k !in this) put(k, v) }  // putIfAbsent только с API 24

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

    /** Конец следующего блока с текстом; null, если дальше заголовок, конец обертки или текст без блока. */
    private fun nextBlock(toks: List<String>, end: Int): Int? {
        var j = end + 1
        while (j < toks.size) {
            val t = toks[j]; val name = if (t.startsWith("<")) nameOf(t) else null
            if (name == null) { if (t.isNotBlank() && !t.startsWith("<")) return null }
            else if (name in headTags) return null
            else if (name in blockTags) {
                if (t.startsWith("</")) return null
                val e = elemEnd(toks, j); if (e < 0) return null
                if (text(toks, j, e).isNotEmpty()) return e
                j = e
            }
            j++
        }
        return null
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

    /** Ссылка блока на абзац метки. Без номера в начале блока она должна быть не меткой ("↩", "назад"), иначе это сам
     *  абзац с меткой, на который ссылается сноска. */
    private fun backLink(toks: List<String>, start: Int, end: Int, file: String, ids: Set<String>, byNumber: Boolean): Boolean {
        for (j in start..end) {
            val t = toks[j]
            if (!t.startsWith("<a") || nameOf(t) != "a") continue
            if (noteKey(file, hrefRe.find(t)?.groupValues?.get(1) ?: continue) !in ids) continue
            if (byNumber || mark(text(toks, j, elemEnd(toks, j).let { if (it < 0) j else it })) == null) return true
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
