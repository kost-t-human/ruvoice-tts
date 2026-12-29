package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ParaKind

/** Выделение текста на странице: сквозные места книги включительно. */
object PageSelection {
    /** Больше через буфер и "Поделиться" не проходит. */
    const val MAX = 100_000
    /** По чему растет выделение: слово, число или код "А0-01". */
    private val UNIT = Regex(Pronounce.WORD.pattern.replace("\\p{L}[", "[\\p{L}\\p{N}][").replace("\\p{M}", "\\p{M}\\p{N}"))

    private fun units(doc: BookDoc, offset: Int) = ReaderRules.para(doc, offset).let { p -> UNIT.findAll(p.text).map { p.start + it.range.first..p.start + it.range.last } }

    /** Слово, на которое показали; его конец тоже считается: касание округляется до ближнего края буквы. */
    fun word(doc: BookDoc, offset: Int): IntRange? = units(doc, offset).toList().let { l -> l.firstOrNull { offset in it } ?: l.firstOrNull { offset == it.last + 1 } }

    /** Край выделения [sel] ведут на место между буквами [to]; [end] - ведут конец. Второй край стоит, перешли через него - ведут уже другой. */
    fun move(sel: IntRange, end: Boolean, to: Int, length: Int): Pair<IntRange, Boolean> {
        val still = if (end) sel.first else sel.last + 1
        val at = to.coerceIn(0, length).coerceIn(still - MAX, still + MAX)
        return if (at > still || at == still && end) (still..maxOf(at - 1, still)) to true else (minOf(at, still - 1) until still) to false
    }

    /** Палец ведут, не отпуская после удержания слова [start]: целыми словами до места [to]. */
    fun grow(doc: BookDoc, start: IntRange, to: Int): IntRange {
        val p = ReaderRules.para(doc, to)
        return if (to > start.last) start.first..maxOf(start.last, units(doc, to).lastOrNull { it.first <= to }?.last ?: (p.start - 2)).coerceAtMost(start.first + MAX - 1)
        else minOf(start.first, units(doc, to).firstOrNull { it.last >= to }?.first ?: (p.start + p.text.length + 1)).coerceAtLeast(start.last - MAX + 1)..start.last
    }

    /** Ровно выделенное; абзацы с новой строки, без картинок, "* * *" и мягких переносов. */
    fun text(doc: BookDoc, sel: IntRange): String {
        val (c0, p0) = doc.paraAt(sel.first)
        return doc.chapters.asSequence().drop(c0).flatMapIndexed { i, c -> if (i == 0) c.paras.drop(p0) else c.paras }.takeWhile { it.start <= sel.last }.filter { !it.kind.stub }
            .map { p -> p.text.substring((sel.first - p.start).coerceIn(0, p.text.length), (sel.last + 1 - p.start).coerceIn(0, p.text.length)).replace("\u00AD", "") }
            .filter { it.isNotEmpty() }.joinToString("\n")
    }

    /** Выделено ровно одно слово. */
    fun single(doc: BookDoc, sel: IntRange): Boolean = ReaderRules.para(doc, sel.first).let { p -> Pronounce.wordAt(p.text, sel.first - p.start) == sel.first - p.start..sel.last - p.start }

    /** Больше слов из выделенного в замены не взять. */
    const val PHRASE = 5
    /** Выделенная фраза в 2-[PHRASE] слов, задетые слова целиком; null - слов не столько или между ними не только пробел и запятая. */
    fun phrase(doc: BookDoc, sel: IntRange): Pronounce? {
        val p = ReaderRules.para(doc, sel.first); if (p.kind == ParaKind.IMAGE || sel.last > p.start + p.text.length) return null
        return Pronounce.phrase(p, sel.first - p.start..sel.last - p.start)?.takeIf { it.parts.size in 2..PHRASE }
    }
}
