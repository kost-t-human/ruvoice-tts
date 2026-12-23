package ru.kost.ruvoice.book

/** Словарик epub: раздел с пометкой glossary. Слова - dt и dd списка, а если списка нет - dfn, объяснение тогда его абзац или следующий. */
internal object Glossary {
    // список живет в памяти, пока книга открыта: толковый словарь целиком сюда не нужен
    private const val MAX = 5000
    private const val MAX_WORD = 200
    private const val MAX_TEXT = 4000
    private const val MAX_ALL = 1_000_000
    private val typeRe = Regex("\\s(epub:type|role)\\s*=\\s*[\"']([^\"']*\\s)?(doc-)?glossary(?=[\\s\"'])", RegexOption.IGNORE_CASE)
    private val spacesRe = Regex("\\s+")

    fun find(toks: BookParser.Tokens): List<Term> {
        val out = ArrayList<Term>(); var i = 0
        while (i < toks.size) {
            // ссылка на словарик помечена так же
            val end = if (opened(toks[i]).let { it != null && it != "a" } && typeRe.containsMatchIn(toks[i])) BookParser.elemEnd(toks, i) else -1
            if (end > i) { out += list(toks, i, end).ifEmpty { terms(toks, i, end) }; i = end }
            i++
        }
        return out
    }

    /** Без повторов и не больше, чем нужно держать в памяти. */
    fun fit(all: List<Term>): List<Term> { var n = 0; return all.distinct().take(MAX).takeWhile { n += it.text.length; n <= MAX_ALL } }

    private fun list(toks: BookParser.Tokens, a: Int, b: Int): List<Term> {
        val out = ArrayList<Term>(); val words = ArrayList<String>(); val about = ArrayList<String>()
        // объяснение у всей группы одно и то же, и в памяти оно одно
        fun flush() { if (about.isNotEmpty()) about.joinToString("\n").take(MAX_TEXT).let { s -> words.mapTo(out) { term(it, s) } }; words.clear(); about.clear() }
        fun part(t: String) = opened(t).let { it == "dt" || it == "dd" }
        var i = a
        while (++i < b) {
            if (!part(toks[i])) continue
            // в html эти теги можно и не закрывать
            val end = BookParser.elemEnd(toks, i).takeIf { it >= i } ?: (i + 1 until b).firstOrNull { part(toks[it]) || toks[it].startsWith("</dl", true) } ?: b
            val word = opened(toks[i]) == "dt"; val s = text(toks, i, end)
            if (word && about.isNotEmpty()) flush()   // у нескольких слов подряд объяснение общее
            if (s.isNotEmpty()) if (word) words += s else about += s
            i = maxOf(i, end - 1)
        }
        flush()
        return out
    }

    private fun terms(toks: BookParser.Tokens, a: Int, b: Int): List<Term> {
        val edges = (a..b).filter { toks[it].startsWith("<") && BookParser.nameOf(toks[it]) in BookParser.blockTags }
        val blocks = edges.zipWithNext().filter { (x, y) -> text(toks, x, y).isNotEmpty() }
        fun dfn(k: Int): Int? = blocks[k].let { (x, y) -> (x + 1 until y).firstOrNull { opened(toks[it]) == "dfn" && BookParser.elemEnd(toks, it) > it } }
        return blocks.indices.mapNotNull { k ->
            val at = dfn(k) ?: return@mapNotNull null
            val word = text(toks, at, BookParser.elemEnd(toks, at)); val all = text(toks, blocks[k].first, blocks[k].second)
            val said = if (all.startsWith(word)) all.substring(word.length).trimStart(' ', '-', '\u2013', '\u2014', ':', '.', ',') else all
            // слово отдельной строкой: объяснение под ним
            term(word, said.ifEmpty { if (k + 1 < blocks.size && dfn(k + 1) == null) text(toks, blocks[k + 1].first, blocks[k + 1].second) else "" }).takeIf { word.isNotEmpty() && it.text.isNotEmpty() }
        }
    }

    private fun term(word: String, text: String) = Term(word.take(MAX_WORD), text.take(MAX_TEXT))

    /** Имя открывающего тега, у остального null. */
    private fun opened(t: String) = if (t.startsWith("<") && !t.startsWith("</")) BookParser.nameOf(t) else null

    /** Текст между токенами [a] и [b]; блоки и переносы строк - пробел. */
    private fun text(toks: List<String>, a: Int, b: Int): String {
        val sb = StringBuilder()
        for (i in a + 1 until b) toks[i].let { t -> if (!t.startsWith("<")) sb.append(t) else if (BookParser.nameOf(t).let { it == "br" || it in BookParser.blockTags }) sb.append(' ') }
        return BookParser.unent(sb.toString()).replace("\u00AD", "").replace(spacesRe, " ").trim()
    }
}
