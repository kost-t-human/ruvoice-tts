package ru.kost.ruvoice.reader

import ru.kost.ruvoice.player.TtsText
import ru.kost.ruvoice.text.Marks
import ru.kost.ruvoice.text.Segment

/** Чтение вокруг места: [text] - само место, пусто - здесь не читается ничего. Ударения - "+" перед буквой. */
data class Said(val before: String, val text: String, val after: String)
/** Место абзаца [from]..[to], которое зазвучит иначе. */
class Change(val from: Int, val to: Int, val was: Said, val now: Said)

/** "Было - станет" одного абзаца, без Android: сравнивается готовый для модели текст, поэтому каскад замен, чужие строки, которые новая
 * сделала сильнее или слабее, и ударения соседей в счет идут. Чем отличаются две цепочки [Why] - списками, правками, правилами, - неважно. */
object Compare {
    /** Слов рядом с местом. */
    private const val NEAR = 4
    /** ponytail: таблица общих слов квадратная; абзац, где изменилось больше, - одно место. */
    private const val MAX_CELLS = 4_000_000L

    /** Что изменится, если вместо [was] читать будет [now]. [a] и [b] - абзац для синтеза у первой и у второй. [keys] - слова, о которых их словари
     * ударений говорят разное; остальное отличие видно и так. [heavy] - обертка вызовов моделей: ударения считаются, только где без них не решить. */
    internal fun para(was: Why, now: Why, a: TtsText, b: TtsText = a, keys: Set<String> = emptySet(), heavy: (() -> List<Why.Word>) -> List<Why.Word> = { it() }): List<Change> {
        val x = was.segments(a); val y = now.segments(b)
        val same = x.toSet().let { s -> y.filterTo(HashSet()) { it in s && !now.asks(it, keys) } }
        if (x == y && x.all { it in same }) return emptyList()
        // общие куски обеим читать одинаково: моделям их не показываем
        fun words(l: List<Segment>, w: Why) = l.flatMap { s -> if (s in same) s.text.split(' ').filter { it.isNotBlank() }.map { Why.Word(it, "= $it", it) } else heavy { w.ready(s) } }
        val p = words(x, was); val q = words(y, now)
        val hunks = hunks(p.map { it.key }, q.map { it.key }); if (hunks.isEmpty()) return emptyList()

        // место в книге - по словам прежнего чтения, которые в ней есть
        val src = was.tokens(a.text); val m = Marks.Matcher(src.map { it.key })
        val at = p.map { m.next(was.key(it.text)) }
        fun near(l: List<Why.Word>, r: IntRange) = Said(l.subList(maxOf(0, r.first - NEAR), r.first).text(), l.subList(r.first, r.last + 1).joinToString(" ") { it.show }, l.subList(r.last + 1, minOf(l.size, r.last + 1 + NEAR)).text())
        return hunks.map { (i, j) ->
            val before = at.subList(0, i.first).lastOrNull { it >= 0 } ?: -1
            val after = at.subList(i.last + 1, at.size).firstOrNull { it >= 0 } ?: src.size
            val here = at.subList(i.first, i.last + 1).filter { it >= 0 }
            val from = (here.firstOrNull() ?: before + 1).coerceIn(0, maxOf(0, src.lastIndex)); val to = maxOf(from, here.lastOrNull() ?: after - 1).coerceAtMost(maxOf(0, src.lastIndex))
            Change(src.getOrNull(from)?.let { a.toSource(it.from) } ?: 0, src.getOrNull(to)?.let { a.toSource(it.to - 1) + 1 } ?: 1, near(p, i), near(q, j))
        }
    }
    /** Одинаково ли обе читают слова [text] сами по себе. Где чтение решают соседи (омограф) - нет: по одному слову о нем не судят. */
    internal fun alone(was: Why, now: Why, text: String, keys: Set<String>, heavy: (() -> List<Why.Word>) -> List<Why.Word> = { it() }): Boolean =
        now.homos(text).isEmpty() && para(was, now, TtsText(text, IntArray(text.length + 1) { it }), keys = keys, heavy = heavy).isEmpty()

    private fun List<Why.Word>.text() = map { it.text }.filter { it.isNotEmpty() }.joinToString(" ")

    /** Где [a] и [b] расходятся: куски того и другого, пустой - [IntRange] с концом перед началом. */
    fun hunks(a: List<String>, b: List<String>): List<Pair<IntRange, IntRange>> {
        var s = 0; while (s < a.size && s < b.size && a[s] == b[s]) s++
        var e = 0; while (e < a.size - s && e < b.size - s && a[a.size - 1 - e] == b[b.size - 1 - e]) e++
        val x = a.subList(s, a.size - e); val y = b.subList(s, b.size - e)
        if (x.isEmpty() && y.isEmpty()) return emptyList()
        val pair = if (x.size.toLong() * y.size > MAX_CELLS) IntArray(x.size) { -1 } else Why.lcs(x, y)
        val out = ArrayList<Pair<IntRange, IntRange>>(); var i = 0; var j = 0
        for (k in 0..x.size) {
            val to = if (k == x.size) y.size else pair[k]
            if (k < x.size && to < 0) continue
            if (k > i || to > j) out += (s + i until s + k) to (s + j until s + to)
            i = k + 1; j = to + 1
        }
        return out
    }

    /** До [most] примеров из [all] по порядку: сперва разные, потом такие же в других местах. */
    fun <T> examples(all: List<T>, most: Int, change: (T) -> Change): List<T> {
        val apart = all.indices.distinctBy { i -> change(all[i]).let { it.was.text to it.now.text } }
        return (apart + (all.indices - apart.toSet())).take(most).sorted().map { all[it] }
    }
}
