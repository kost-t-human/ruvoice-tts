package ru.kost.ruvoice

import ru.kost.ruvoice.text.Replacements

/** Лишнее в одном списке, без Android. Строки называются номерами в файле. Regex-замены, комментарии, выключенные и непонятные строки не
 * трогает и не показывает. */
object DictClean {
    /** Строка [keep] и ее точные копии [extra] выше по списку: без них читается так же, ключ повторен ниже. */
    class Repeat(val keep: Int, val extra: List<Int>)
    /** Один ключ, а чтения разные: действует нижняя строка [wins], [idle] - нет. */
    class Rival(val wins: Int, val idle: List<Int>)
    /** [acting] - строки, которые в этом списке действуют. */
    class Found(val repeats: List<Repeat>, val rivals: List<Rival>, val acting: List<Int>) {
        val extra: Set<Int> = repeats.flatMapTo(HashSet()) { it.extra }
    }

    /** Ключ строки, каким его различает чтение, и что по ней читать. */
    internal fun entry(kind: Dicts.Kind, line: String): Pair<String, String>? =
        if (kind == Dicts.Kind.STRESS) DictLines.parseStress(line)?.let { (w, v) -> w.lowercase() to v.lowercase() }
        else Replacements.split(line)?.takeIf { !it.first.startsWith("~") }?.let { (k, v) -> Replacements.sameKey(k) to if (v.equals("{skip}", true)) "" else v }

    /** null - [stop]. */
    fun find(kind: Dicts.Kind, lines: List<String>, stop: () -> Boolean = { false }): Found? {
        val byKey = LinkedHashMap<String, ArrayList<Pair<Int, String>>>()
        for ((i, line) in lines.withIndex()) {
            if (i % 1000 == 0 && stop()) return null
            entry(kind, line)?.let { (k, v) -> byKey.getOrPut(k) { ArrayList(1) } += i to v }
        }
        val repeats = ArrayList<Repeat>(); val rivals = ArrayList<Rival>(); val acting = ArrayList<Int>(byKey.size)
        for (all in byKey.values) {
            acting += all.last().first; if (all.size == 1) continue
            val kept = all.groupBy({ it.second }, { it.first }).values.sortedBy { it.last() }
            for (same in kept) if (same.size > 1) repeats += Repeat(same.last(), same.dropLast(1))
            if (kept.size > 1) rivals += Rival(kept.last().last(), kept.dropLast(1).map { it.last() })
        }
        return Found(repeats, rivals, acting)
    }

    /** Список [text] без строк [drop], порядок остальных прежний. */
    fun without(text: String, drop: Set<Int>): String = text.split('\n').filterIndexed { i, _ -> i !in drop }.joinToString("\n")

    /** Слова, на которых видно, что дает строка; null - маска или одни знаки, по самой строке не судят. */
    fun sample(kind: Dicts.Kind, line: String): String? {
        val key = (if (kind == Dicts.Kind.STRESS) DictLines.parseStress(line) else Replacements.split(line))?.first ?: return null
        if (kind == Dicts.Kind.STRESS) return key
        val k = if (key.length > 1 && (key[0] == '$' || key.startsWith("##"))) key.substring(1) else key
        return k.takeIf { !key.startsWith("~") && '*' !in k && k.any(Char::isLetterOrDigit) }
    }

    /** Без каких из строк [all] читается так же, даже если убрать их все сразу. [same] - какие из данных выдержали это: остальные нужны, они
     * возвращаются в список, и проверка - заново, ведь вернувшаяся меняет и соседей. null - бросили. */
    fun idle(all: Set<Int>, same: (Set<Int>) -> Set<Int>?): Set<Int>? {
        var s = all
        while (s.isNotEmpty()) { val ok = same(s) ?: return null; if (ok.size == s.size) break; s = ok }
        return s
    }
}
