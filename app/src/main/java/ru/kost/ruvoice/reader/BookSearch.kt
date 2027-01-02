package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind

/** Поиск по книге и ее сноскам проходом по абзацам: без учета регистра, е = ё, пробелы любые. Не на главном потоке.
 * [forms] - искать не [query], а эти слова целиком и только в самом тексте. [stop] - запрос устарел. */
class BookSearch(private val doc: BookDoc, query: String, forms: Set<String>? = null, private val stop: () -> Boolean = { false }) {
    /** [offset] - начало совпадения в книге, [snippet] - строка вокруг, [mark] - совпадение в ней. [note] - нашлось в сноске, [offset] тогда у ее метки. */
    data class Hit(val offset: Int, val snippet: String, val mark: IntRange, val note: Boolean = false)

    private val q = fold(query).trim().replace(Regex(" +"), " ")
    private val words = forms?.mapTo(HashSet()) { fold(it) }
    /** Есть в каждом из [words]: абзацы без него по словам не разбирать. Апостроф в книге бывает и другой. */
    private val common = words?.reduceOrNull { a, b -> a.commonPrefixWith(b) }.orEmpty().substringBefore('\'')
    private val paras = doc.chapters.flatMap { it.paras }.filter { it.kind != ParaKind.IMAGE && it.text.isNotEmpty() }

    /** Уже прочитанное: до [limit] совпадений, начавшихся раньше [from], ближние первыми. */
    fun before(from: Int, limit: Int): List<Hit> = find(limit, paras.indices.reversed().asSequence().filter { paras[it].start < from }) { i ->
        all(i).filter { it.offset < from }.asReversed()
    }

    /** По ходу книги: до [limit] совпадений с места [from], начавшихся раньше [to]. */
    fun after(from: Int, limit: Int, to: Int = Int.MAX_VALUE): List<Hit> = find(limit, paras.indices.asSequence().filter { paras[it].run { start + text.length > from && start < to } }) { i ->
        all(i).filter { it.offset in from until to }
    }

    private fun find(limit: Int, order: Sequence<Int>, at: (Int) -> List<Hit>): List<Hit> {
        val out = ArrayList<Hit>()
        if (q.isEmpty() && words == null) return out
        for (i in order) {
            if (stop()) return emptyList()
            for (h in at(i)) { out += h; if (out.size == limit) return out }
        }
        return out
    }

    /** Сноски по абзацам с их первой меткой: вторая ссылка на ту же сноску места не добавляет. */
    private val notes: Map<Int, List<NoteRef>> by lazy { val seen = HashSet<String>(); paras.withIndex().associate { (i, p) -> i to p.notes.filter { it.id in doc.notes && seen.add(it.id) } }.filterValues { it.isNotEmpty() } }

    /** Совпадения абзаца [i] и его сносок по порядку. Из сноски одно: место у всех одно, и следующая порция не знала бы, с какого продолжать. */
    private fun all(i: Int): List<Hit> {
        val p = paras[i]; val own = matches(p.text).map { hit(p, it.first, it.last + 1 - it.first) }
        val refs = if (words == null) notes[i] else null
        // запрос нашел и саму метку: место у них одно, и граница порций потеряла бы вторую запись
        return if (refs == null) own else (own + refs.filter { n -> own.none { it.offset == ReaderRules.mark(p, n) } }.mapNotNull { n ->
            doc.notes[n.id]!!.firstNotNullOfOrNull { b -> matches(b.text).firstOrNull()?.let { hit(b, it.first, it.last + 1 - it.first) } }?.copy(offset = ReaderRules.mark(p, n), note = true)
        }).sortedBy { it.offset }
    }

    private fun matches(text: String): List<IntRange> {
        val t = fold(text); val out = ArrayList<IntRange>()
        if (words != null) return if (common !in t && '\u00AD' !in t && '\u0301' !in t) out
            else Pronounce.WORD.findAll(t).filter { Pronounce.clean(it.value) in words }.mapTo(out) { it.range }
        var k = t.indexOf(q)
        while (k >= 0) { out += k until k + q.length; k = t.indexOf(q, k + q.length) }
        return out
    }

    companion object {
        private const val AROUND = 40
        /** Место [k] длиной [n] в абзаце [p] со словами вокруг. */
        fun hit(p: Para, k: Int, n: Int): Hit {
            val t = p.text; val end = k + n
            var a = (k - AROUND).coerceAtLeast(0); var b = (end + AROUND).coerceAtMost(t.length)
            // до границы слова, но не внутрь совпадения
            if (a > 0) a = t.indexOf(' ', a).let { if (it in 0 until k) it + 1 else a }
            if (b < t.length) b = t.lastIndexOf(' ', b).let { if (it > end) it else b }
            val pre = if (a > 0) "…" else ""
            return Hit(p.start + k, pre + t.substring(a, b) + if (b < t.length) "…" else "", (pre.length + k - a) until (pre.length + end - a))
        }
        /** Той же длины, что исходный: смещения совпадают. */
        fun fold(s: String) = String(CharArray(s.length) { i -> when (val c = s[i].lowercaseChar()) { 'ё' -> 'е'; else -> if (c.isWhitespace()) ' ' else c } })
    }
}
