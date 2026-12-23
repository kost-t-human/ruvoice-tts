package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para

/** Что в книге не читать вслух. Правила заводит человек с места в книге или на все книги ([PlayerPrefs.brackets]), сами собой они не появляются. */
sealed class SkipRule {
    /** Абзац с таким текстом, где бы он ни стоял: имя сайта, водяной знак. */
    data class Line(val text: String) : SkipRule()
    /** Все в круглых или, [square], в квадратных скобках. */
    data class Brackets(val square: Boolean) : SkipRule()
}

/** [count] - сколько мест книги замолчит. */
data class Offer(val rule: SkipRule, val count: Int)

object SkipRules {
    /** Длиннее - уже не вставка, а текст книги; без пары скобка тоже нашла бы себе чужую за страницу отсюда. */
    const val MAX = 300
    private const val REPEATS = 3

    /** Что можно не читать в месте [offset] (или в куске абзаца до [to]) и сколько такого в книге. */
    fun offer(doc: BookDoc, offset: Int, to: Int = offset): List<Offer> =
        at(doc, offset, to).map { r -> Offer(r, paras(doc).sumOf { p -> if (r is SkipRule.Line) (if (same(p.text, r.text)) 1 else 0) else spans(p, listOf(r)).size }) }

    /** Сколько мест книги молчит по [rules]. */
    fun count(doc: BookDoc, rules: List<SkipRule>): Int = if (rules.isEmpty()) 0 else paras(doc).sumOf { spans(it, rules).size }

    /** То же без счета: чтец спрашивает о каждом абзаце страницы. */
    fun at(doc: BookDoc, offset: Int, to: Int = offset): List<SkipRule> {
        val p = doc.paraAt(offset).let { (c, i) -> doc.chapters.getOrNull(c)?.paras?.getOrNull(i) } ?: return emptyList()
        if (p.kind.stub || p.text.isBlank()) return emptyList()
        val line = SkipRule.Line(p.text.trim()).takeIf { it.text.length <= MAX && paras(doc).filter { q -> same(q.text, it.text) }.take(REPEATS).count() == REPEATS }
        val brackets = listOf(false, true).map(SkipRule::Brackets).filter { r -> spans(p, listOf(r)).any { it.first + p.start <= to && it.last + p.start >= offset } }
        return listOfNotNull(line) + brackets
    }

    /** Что в абзаце молчит: куски его текста по порядку, друг на друга не заходят. Метка сноски молчит и сама, ею ведает
     * настройка сносок. */
    fun spans(para: Para, rules: List<SkipRule>): List<IntRange> {
        val t = para.text
        if (rules.isEmpty() || para.kind.stub || t.isEmpty()) return emptyList()
        if (rules.any { it is SkipRule.Line && same(t, it.text) }) return listOf(t.indices)
        val labels = TtsTexts.labels(para)
        val all = rules.filterIsInstance<SkipRule.Brackets>().flatMap { pairs(t, it.square) }
            .filter { r -> labels.none { it.at - it.label.length <= r.first && r.last < it.at } }.sortedBy { it.first }
        val out = ArrayList<IntRange>()
        for (r in all) { val l = out.lastOrNull(); if (l == null || r.first > l.last) out += r else if (r.last > l.last) out[out.size - 1] = l.first..r.last }
        return out
    }

    /** Скобки с парой не длиннее [MAX], внутренние вместе с внешними. */
    private fun pairs(t: String, square: Boolean): List<IntRange> {
        val open = if (square) '[' else '('; val close = if (square) ']' else ')'
        if (t.indexOf(open) < 0) return emptyList()
        val opened = ArrayList<Int>(); val out = ArrayList<IntRange>()
        for (i in t.indices) when {
            t[i] == open -> if (!smiley(t, i)) opened += i
            t[i] == close && opened.isNotEmpty() && !smiley(t, i) -> {
                val from = opened.removeAt(opened.size - 1)
                if (i - from < MAX) { out.removeAll { it.first > from }; out += from..i }
            }
        }
        return out
    }

    /** ":)", ";-)", ":(" - не скобка. "см.:(ниже)" - скобка. */
    private fun smiley(t: String, i: Int): Boolean {
        val eyes = t.getOrNull(if (t.getOrNull(i - 1) == '-') i - 2 else i - 1) ?: return false
        return eyes in ":;=" && (t[i] == ')' || t[i] == '(' && t.getOrNull(i + 1)?.isLetterOrDigit() != true)
    }

    /** Пробелы, регистр и мягкие переносы не в счет. Без новых строк: сверяется с каждым абзацем книги. */
    private fun same(a: String, b: String): Boolean {
        fun String.next(from: Int): Int { var i = from; while (i < length && (this[i].isWhitespace() || this[i] == '\u00AD')) i++; return i }
        var i = a.next(0); var j = b.next(0)
        while (i < a.length && j < b.length) {
            if (!a[i].equals(b[j], ignoreCase = true)) return false
            i = a.next(i + 1); j = b.next(j + 1)
        }
        return i == a.length && j == b.length
    }

    private fun paras(doc: BookDoc) = doc.chapters.asSequence().flatMap { it.paras }.filter { !it.kind.stub }
}
