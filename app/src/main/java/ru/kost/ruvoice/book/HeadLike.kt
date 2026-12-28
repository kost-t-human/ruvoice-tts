package ru.kost.ruvoice.book

/** Главы там, где файл их не отметил. Меняются только [BookDoc.chapters]: абзацы и их места в книге прежние, закладки и правки целы. */
object HeadLike {
    /** Длиннее заголовков не бывает. */
    const val MAX = 80
    private val numberRe = Regex("""(\D*)(\d{1,4})(.*)""")
    private val spaceRe = Regex("""\s+""")

    private fun norm(s: String) = s.replace(spaceRe, " ").trim()
    private fun shown(p: Para) = !p.kind.stub && p.text.isNotBlank()
    private fun word(p: Para) = if (shown(p) && p.text.length <= MAX * 2) TxtBook.headWord(norm(p.text)) else null
    /** Чем короткий абзац выделен целиком: заголовок, подзаголовок, жирный; null - ничем. */
    private fun look(p: Para): Any? = when {
        !shown(p) || norm(p.text).length > MAX || p.text.none { it.isLetterOrDigit() } -> null   // "* * *" - не заголовок
        p.kind == ParaKind.TITLE || p.kind == ParaKind.SUBTITLE -> p.kind
        p.styles.sumOf { if (it.style == Style.BOLD) it.end - it.start else 0 } >= p.text.trim().length -> Style.BOLD
        else -> null
    }

    /** Книга без оглавления, а в тексте стоят "Глава 1", "Пролог", "II": делится по ним. */
    fun auto(doc: BookDoc): BookDoc {
        if (doc.toc.count { it.title.isNotBlank() } > 1) return doc
        val ps = doc.chapters.flatMap { it.paras }; val all = ps.indices.filter { word(ps[it]) != null }
        // римские числа внутри глав - уже не главы
        val at = unlisted(ps, all.takeIf { l -> l.count { word(ps[it])!!.let { w -> w != "" && w !in SOLO } } < 2 } ?: all.filter { word(ps[it]) != "" }) { word(ps[it])!! }
        // глав вышло меньше, чем в файле, пусть и безымянных: файл знает лучше
        return if (at.size < 2) doc else cut(doc, ps, at).takeIf { r -> r.toc.size >= doc.toc.count { it.paras.any(::shown) } } ?: doc
    }

    /** Начала абзацев, похожих на заголовок [sample] из этой книги, вместе с ним самим. */
    fun find(doc: BookDoc, sample: String): List<Int> = doc.chapters.flatMap { it.paras }.let { ps -> like(ps, sample).map { ps[it].start } }
    /** Разделить книгу по заголовкам, похожим на [sample]; пустой или одинокий - книга как в файле. */
    fun apply(doc: BookDoc, sample: String): BookDoc {
        if (sample.isBlank()) return doc
        val ps = doc.chapters.flatMap { it.paras }; val at = like(ps, sample)
        return if (at.size < 2) doc else cut(doc, ps, at)
    }

    private fun like(ps: List<Para>, sample: String): List<Int> {
        val s = norm(sample); if (s.isEmpty()) return emptyList()
        fun some(fits: (Para) -> Boolean) = ps.indices.filter { shown(ps[it]) && fits(ps[it]) }
        val same = some { norm(it.text) == s }; val own = same.firstOrNull()?.let { look(ps[it]) }
        // одинокому образцу ("Пролог", "Лето 1941") похожих ищем иначе: по виду, а нет вида - среди всех слов заголовков
        TxtBook.headWord(s)?.let { w ->
            val l = some { word(it) == w }; val r = unlisted(ps, l) { w }.ifEmpty { l }; if (r.size > 1) return r
            if (own == null) return unlisted(ps, some { word(it) != null }) { word(ps[it])!! }.ifEmpty { l }
        }
        numberRe.matchEntire(s)?.takeIf { s.length <= MAX }?.destructured?.let { (name, _, tail) ->
            val bare = name.none { it.isLetter() }
            val l = some { p ->
                val m = norm(p.text).takeIf { it.length <= MAX }?.let(numberRe::matchEntire)?.groupValues
                // у числа без слова ("12", "3. Лес") держимся и за остальное: с числа начинаются и простые фразы
                m != null && m[1].equals(name, true) && (!bare || look(p) == own && m[3].take(1) == tail.take(1) && (m[3].lastOrNull() in ENDS) == (tail.lastOrNull() in ENDS))
            }
            val r = unlisted(ps, l) { "" }.ifEmpty { l }; if (r.size > 1 || own == null) return r
        }
        return if (own != null) some { look(it) == own } else same
    }
    private val SERIES = setOf("книга", "том", "book", "volume")
    private val SOLO = setOf("пролог", "эпилог", "епілог", "эпілог", "prologue", "epilogue")
    private val ENDS = setOf('.', ',', ';', ':', '!', '?', '…')

    /** Без оглавления, набранного текстом: три и больше заголовка с одним словом [word] подряд, а книг серии и две:
     * "Глава 1" и "Глава первая" рядом - заголовок одной главы. Если за списком сразу идет сама глава, она остается. */
    private fun unlisted(ps: List<Para>, at: List<Int>, word: (Int) -> String): List<Int> {
        val runs = ArrayList<ArrayList<Int>>()
        for (i in at) if (runs.isNotEmpty() && (runs.last().last() + 1 until i).none { shown(ps[it]) }) runs.last() += i else runs += arrayListOf(i)
        fun key(i: Int) = norm(ps[i].text).lowercase().split(' ').take(2).joinToString(" ") { w -> w.trim { !it.isLetterOrDigit() } }
        return runs.flatMap { r ->
            val n = r.groupingBy(word).eachCount()
            when {
                n.none { (w, k) -> k >= if (w in SERIES) 2 else 3 } -> r
                r.dropLast(1).any { key(it) == key(r.last()) } -> listOf(r.last())
                // впереди только книги серии, за ними сразу "Глава 1"; иначе и остальное из оглавления
                else -> r.dropWhile { word(it) in SERIES }.takeIf { t -> t.size < 3 && t.none { word(it) in SERIES } }.orEmpty()
            }
        }
    }

    private class Cut(val at: Int, var title: String, val level: Int)
    /** Глава начинается своим заголовком: так ее отметил файл или нашел [auto]. */
    private fun headed(c: Chapter) = c.title.isNotBlank() && c.paras.firstOrNull(::shown)?.let { it.kind == ParaKind.TITLE || word(it) != null || norm(it.text).removeSuffix(".") == norm(c.title) } == true
    /** Главы с абзацев [at]; прежние главы, которые начинаются заголовком, остаются. Заголовки подряд ("Часть 2", "Глава 5") - одна глава. */
    private fun cut(doc: BookDoc, ps: List<Para>, at: List<Int>): BookDoc {
        val cuts = java.util.TreeMap<Int, Cut>(); var n = 0
        for (c in doc.chapters) { if (!c.part && headed(c)) cuts[n] = Cut(n, c.title, c.level); n += c.paras.size }
        for (i in at) if (i !in cuts) cuts[i] = Cut(i, norm(ps[i].text).removeSuffix("."), 0)
        fun bare(from: Int, to: Int) = (from until to).all { it in cuts || !shown(ps[it]) || ps[it].kind == ParaKind.TITLE }
        val out = ArrayList<Cut>()
        for (c in cuts.values) {
            val was = out.lastOrNull()
            if (was == null || !bare(was.at, c.at)) out += c
            else if (was.title.isBlank() || norm(was.title).equals(norm(doc.title), true)) was.title = c.title
            else if (c.title !in was.title) was.title = was.title.trimEnd('.') + ". " + c.title
        }
        // до первой главы только название книги - оно остается с ней
        if (out[0].at > 0) out.add(0, Cut(0, doc.chapters[0].title.ifBlank { doc.title }, 0)).also { if (bare(0, out[1].at)) { val c = out.removeAt(1); out[0] = Cut(0, c.title, c.level) } }
        val chapters = out.flatMapIndexed { i, c -> BookParser.splitChapter(Chapter(c.title, ps.subList(c.at, out.getOrNull(i + 1)?.at ?: ps.size).toList(), c.level)) }
        return doc.copy(chapters = chapters).also { it.torn = doc.torn; it.chessKnown = doc.chessKnown }
    }
}
